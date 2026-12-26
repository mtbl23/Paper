/*
 * AES-128-CFB8 encryption of many independent streams at once.
 *
 * CFB8 needs one AES block for every byte, and the next block depends on the byte before it. So one stream can only use a fraction of the
 * AES units of a core: they accept a new instruction every cycle or two, but take several cycles to finish one. Here up to 8 streams with
 * different keys advance side by side. A stream that ends is replaced by the next one that waits.
 *
 * No C library is needed (see build.sh), so the same file runs with every glibc and with musl. AES instructions take the same time for
 * every key and every text.
 */
#include <stddef.h>
#include <stdint.h>

#define LANES 8
#define ROUNDS 10
#define MAX_STREAMS 512 /* sorted at once; more are done in several parts */
#define INLINE static inline __attribute__((always_inline))

#if defined(__x86_64__)
#include <cpuid.h>
#include <immintrin.h>
typedef __m128i vec;
INLINE vec load(const void *p) { return _mm_loadu_si128((const __m128i *)p); }
INLINE void store(void *p, vec v) { _mm_storeu_si128((__m128i *)p, v); }
INLINE vec zero(void) { return _mm_setzero_si128(); }
#elif defined(__aarch64__)
#include <arm_neon.h>
typedef uint8x16_t vec;
INLINE vec load(const void *p) { return vld1q_u8((const uint8_t *)p); }
INLINE void store(void *p, vec v) { vst1q_u8((uint8_t *)p, v); }
INLINE vec zero(void) { return vdupq_n_u8(0); }
#else
#error "only x86_64 and arm64"
#endif

/* What the caller keeps for a stream: STREAM_BYTES bytes without alignment. */
typedef struct {
    uint8_t key[(ROUNDS + 1) * 16];
    uint8_t last[16]; /* the last 16 bytes of the encrypted stream */
} stream;

/* One buffer. The rows of a stream follow one another, in the order of the stream; a stream must not come back after another one. */
typedef struct {
    int64_t stream;
    int64_t data;
    int64_t length;
} row;

typedef struct {
    vec key[ROUNDS + 1][LANES]; /* side by side, so that a step needs no pointer per lane */
    vec last[LANES];
    vec text[LANES + 1]; /* 16 bytes of each lane; the loads of a step reach 3 bytes past the last one */
} work;

typedef struct {
    stream *to;
    const row *at, *end; /* the current row, and the end of the rows of this stream */
    uint8_t *data;
    int64_t left; /* in the current row; 0 only when the stream is done */
    int taken; /* bytes of text in this step */
} lane;

typedef struct {
    const row *from, *end;
    int size; /* class of length */
} waiting;

/* ---- 16 bytes of N lanes: text -> last ---- */

/* Without this compilers copy all keys to the stack before the loop. */
#define KEYS_IN_PLACE __asm__ volatile("" : : : "memory");

#if defined(__x86_64__)
#define STEP(N) \
static __attribute__((noinline)) void step##N(work *w) { \
    vec v[N], x[N]; \
    _Pragma("GCC unroll 8") for (int l = 0; l < N; l++) v[l] = w->last[l]; \
    for (size_t i = 0; i < 16; i++) { \
        KEYS_IN_PLACE \
        _Pragma("GCC unroll 8") for (int l = 0; l < N; l++) x[l] = _mm_xor_si128(v[l], w->key[0][l]); \
        _Pragma("GCC unroll 9") for (int r = 1; r < ROUNDS; r++) \
            _Pragma("GCC unroll 8") for (int l = 0; l < N; l++) x[l] = _mm_aesenc_si128(x[l], w->key[r][l]); \
        _Pragma("GCC unroll 8") for (int l = 0; l < N; l++) { \
            x[l] = _mm_aesenclast_si128(x[l], w->key[ROUNDS][l]); \
            /* only the lowest byte counts, the others fall out of the shift */ \
            x[l] = _mm_xor_si128(x[l], _mm_loadu_si32((const uint8_t *)&w->text[l] + i)); \
            v[l] = _mm_alignr_epi8(x[l], v[l], 1); \
        } \
    } \
    _Pragma("GCC unroll 8") for (int l = 0; l < N; l++) w->last[l] = v[l]; \
}
#else
#define STEP(N) \
static __attribute__((noinline)) void step##N(work *w) { \
    vec v[N], x[N]; \
    _Pragma("GCC unroll 8") for (int l = 0; l < N; l++) v[l] = w->last[l]; \
    for (size_t i = 0; i < 16; i++) { \
        KEYS_IN_PLACE \
        _Pragma("GCC unroll 8") for (int l = 0; l < N; l++) x[l] = v[l]; \
        _Pragma("GCC unroll 9") for (int r = 0; r < ROUNDS - 1; r++) \
            _Pragma("GCC unroll 8") for (int l = 0; l < N; l++) x[l] = vaesmcq_u8(vaeseq_u8(x[l], w->key[r][l])); \
        _Pragma("GCC unroll 8") for (int l = 0; l < N; l++) { \
            x[l] = veorq_u8(vaeseq_u8(x[l], w->key[ROUNDS - 1][l]), w->key[ROUNDS][l]); \
            x[l] = veorq_u8(x[l], vreinterpretq_u8_u32(vdupq_n_u32(*((const uint8_t *)&w->text[l] + i)))); \
            v[l] = vextq_u8(v[l], x[l], 1); \
        } \
    } \
    _Pragma("GCC unroll 8") for (int l = 0; l < N; l++) w->last[l] = v[l]; \
}
#endif
STEP(8)
STEP(4)
STEP(1)

/* ---- lanes ---- */

INLINE void next_row(lane *l) {
    while (l->left == 0 && ++l->at < l->end) {
        l->data = (uint8_t *)l->at->data;
        l->left = l->at->length;
    }
}

/* False when the stream has no bytes. */
static int begin(work *w, lane *l, int slot, const waiting *from) {
    l->to = (stream *)from->from->stream;
    l->end = from->end;
    l->at = from->from;
    l->data = (uint8_t *)l->at->data;
    l->left = l->at->length;
    next_row(l);
    if (l->left == 0) {
        return 0;
    }
    for (int r = 0; r <= ROUNDS; r++) {
        w->key[r][slot] = load(l->to->key + 16 * r);
    }
    w->last[slot] = load(l->to->last);
    return 1;
}

/* Fewer than 16 bytes in this row: the next rows of the stream fill up, as far as there are any. */
static void gather(work *w, const lane *from, int slot) {
    lane l = *from;
    volatile uint8_t *to = (volatile uint8_t *)&w->text[slot];
    int n = 0;
    while (n < 16 && l.left > 0) {
        to[n++] = *l.data++;
        l.left--;
        next_row(&l);
    }
    ((lane *)from)->taken = n;
}

static void scatter(work *w, lane *l, int slot, const uint8_t *before) {
    uint8_t all[32];
    store(all, load(before));
    store(all + 16, w->last[slot]);
    for (int i = 0; i < l->taken; i++) {
        *l->data++ = all[16 + i];
        l->left--;
        next_row(l);
    }
    w->last[slot] = load(all + l->taken); /* the lane ran on past the end of the stream */
}

static void run(work *w, const waiting *streams, int count) {
    lane lanes[LANES];
    uint8_t before[LANES][16];
    int active = 0, next = 0;
    while (active < LANES && next < count) {
        active += begin(w, &lanes[active], active, &streams[next++]);
    }
    while (active > 0) {
        for (int i = 0; i < active; i++) {
            lane *l = &lanes[i];
            if (l->left >= 16) {
                w->text[i] = load(l->data);
            } else {
                store(before[i], w->last[i]);
                gather(w, l, i);
            }
        }
        if (active > 4) {
            step8(w);
        } else if (active > 1) {
            step4(w);
        } else {
            step1(w);
        }
        for (int i = active - 1; i >= 0; i--) {
            lane *l = &lanes[i];
            if (l->left >= 16) {
                store(l->data, w->last[i]);
                l->data += 16;
                l->left -= 16;
                next_row(l);
            } else {
                scatter(w, l, i, before[i]);
            }
            if (l->left > 0) {
                continue;
            }
            store(l->to->last, w->last[i]);
            int filled = 0;
            while (!filled && next < count) {
                filled = begin(w, l, i, &streams[next++]);
            }
            if (!filled && i != --active) { /* the lanes above this one are done with this step */
                *l = lanes[active];
                for (int r = 0; r <= ROUNDS; r++) {
                    w->key[r][i] = w->key[r][active];
                }
                w->last[i] = w->last[active];
            }
        }
    }
}

/*
 * ---- exported: the native methods of io.papermc.paper.network.CipherLanes ----
 * They take and return numbers only, so jni.h is not needed for the first two arguments (environment and class).
 */
#define JNI(type, name) __attribute__((visibility("default"))) type Java_io_papermc_paper_network_CipherLanes_##name

JNI(int32_t, streamBytes0)(void *env, void *cls) {
    return (int32_t)sizeof(stream);
}

/* 1 when this CPU has the instructions that the other functions use. */
#if defined(__x86_64__)
JNI(int32_t, supported0)(void *env, void *cls) {
    unsigned a, b, c, d;
    if (!__get_cpuid(1, &a, &b, &c, &d)) {
        return 0;
    }
    return (c & bit_AES) != 0 && (c & bit_SSSE3) != 0;
}
#elif defined(__linux__)
extern unsigned long getauxval(unsigned long type) __attribute__((weak)); /* of the C library of the process */
JNI(int32_t, supported0)(void *env, void *cls) {
    return getauxval != NULL && (getauxval(16 /* AT_HWCAP */) & (1UL << 3) /* HWCAP_AES */) != 0;
}
#else
JNI(int32_t, supported0)(void *env, void *cls) {
    return 1; /* every Mac with an arm64 CPU */
}
#endif

/* key and iv: 16 bytes each */
JNI(void, init0)(void *env, void *cls, int64_t stream_address, int64_t key_address, int64_t iv_address) {
    stream *const s = (stream *)stream_address;
    const uint8_t *const key = (const uint8_t *)key_address, *const iv = (const uint8_t *)iv_address;
    const vec first = load(iv);
    vec k = load(key);
    store(s->last, first);
    store(s->key, k);
#if defined(__x86_64__)
#define EXPAND(i, rcon) { \
        const vec g = _mm_shuffle_epi32(_mm_aeskeygenassist_si128(k, rcon), 0xff); \
        k = _mm_xor_si128(k, _mm_slli_si128(k, 4)); \
        k = _mm_xor_si128(k, _mm_slli_si128(k, 8)); \
        k = _mm_xor_si128(k, g); \
        store(s->key + 16 * (i), k); \
    }
    EXPAND(1, 0x01) EXPAND(2, 0x02) EXPAND(3, 0x04) EXPAND(4, 0x08) EXPAND(5, 0x10)
    EXPAND(6, 0x20) EXPAND(7, 0x40) EXPAND(8, 0x80) EXPAND(9, 0x1b) EXPAND(10, 0x36)
#else
    static const uint8_t rcon[ROUNDS] = {0x01, 0x02, 0x04, 0x08, 0x10, 0x20, 0x40, 0x80, 0x1b, 0x36};
    for (int i = 0; i < ROUNDS; i++) {
        uint32x4_t words = vreinterpretq_u32_u8(k);
        /* the last word in every column: the rows do not move then, so this is SubWord */
        const uint32_t sub = vgetq_lane_u32(vreinterpretq_u32_u8(vaeseq_u8(vreinterpretq_u8_u32(vdupq_laneq_u32(words, 3)), zero())), 0);
        const uint32x4_t none = vdupq_n_u32(0);
        words = veorq_u32(words, vextq_u32(none, words, 3));
        words = veorq_u32(words, vextq_u32(none, words, 2));
        words = veorq_u32(words, vdupq_n_u32((sub >> 8 | sub << 24) ^ rcon[i]));
        k = vreinterpretq_u8_u32(words);
        store(s->key + 16 * (i + 1), k);
    }
#endif
}

/* Encrypts all rows in place. */
JNI(void, encrypt0)(void *env, void *cls, int64_t rows_address, int32_t count) {
    const row *rows = (const row *)rows_address;
    work w;
    waiting found[MAX_STREAMS], sorted[MAX_STREAMS];
    for (int i = 0; i < LANES; i++) {
        w.last[i] = w.text[i] = zero(); /* idle lanes compute something, too */
        for (int r = 0; r <= ROUNDS; r++) {
            w.key[r][i] = zero();
        }
    }
    const row *const end = rows + count;
    while (rows < end) {
        /* The longest first: the lanes then end at about the same time. By power of two and the bit below it. */
        int first[2 * 64 + 1];
        for (int i = 0; i <= 2 * 64; i++) {
            first[i] = 0;
        }
        int streams = 0;
        while (rows < end && streams < MAX_STREAMS) {
            waiting *f = &found[streams++];
            int64_t bytes = 0;
            f->from = rows;
            do {
                bytes += rows->length;
            } while (++rows < end && rows->stream == f->from->stream);
            f->end = rows;
            const int bits = 63 - __builtin_clzll((uint64_t)bytes << 1 | 1);
            f->size = 2 * (63 - bits) + (bits > 0 && ((uint64_t)bytes << 1 >> (bits - 1) & 1) == 0);
            first[f->size + 1]++;
        }
        for (int i = 0; i < 2 * 64; i++) {
            first[i + 1] += first[i];
        }
        for (int i = 0; i < streams; i++) {
            sorted[first[found[i].size]++] = found[i];
        }
        run(&w, sorted, streams);
    }
    /* no keys stay on the stack */
    for (int i = 0; i < LANES; i++) {
        for (int r = 0; r <= ROUNDS; r++) {
            w.key[r][i] = zero();
        }
    }
    __asm__ volatile("" : : "r"(&w) : "memory");
}
