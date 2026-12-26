/*
 * AES-128-CFB8 decryption for the test clients, class lab.load.Decrypt. Every byte needs one AES block, but all blocks are known from the
 * start (the 16 encrypted bytes before it), so 8 go through the CPU at once. Written apart from the server's encryption on purpose: a mistake
 * there must not cancel out here. No C library needed; no jni.h either, because only numbers are passed.
 */
#include <stddef.h>
#include <stdint.h>

#define JNI(type, name) __attribute__((visibility("default"))) type Java_lab_load_Decrypt_##name
#define EACH _Pragma("GCC unroll 8") for (int l = 0; l < 8; l++)

#if defined(__x86_64__)
#include <cpuid.h>
#include <immintrin.h>
typedef __m128i vec;
#define LOAD(p) _mm_loadu_si128((const __m128i *)(p))
#define STORE(p, v) _mm_storeu_si128((__m128i *)(p), v)
#define FIRST(v) ((uint8_t)_mm_cvtsi128_si32(v))
JNI(int32_t, supported)(void *env, void *cls) {
    unsigned a, b, c, d;
    return __get_cpuid(1, &a, &b, &c, &d) && (c & bit_AES) != 0;
}
static void expand(vec *rk, const uint8_t *key) {
    vec k = rk[0] = LOAD(key);
#define EXPAND(i, rcon) { const vec g = _mm_shuffle_epi32(_mm_aeskeygenassist_si128(k, rcon), 0xff); \
        for (int j = 0; j < 3; j++) k = _mm_xor_si128(k, _mm_slli_si128(k, 4)); \
        rk[i] = k = _mm_xor_si128(k, g); }
    EXPAND(1, 1) EXPAND(2, 2) EXPAND(3, 4) EXPAND(4, 8) EXPAND(5, 16) EXPAND(6, 32) EXPAND(7, 64) EXPAND(8, 128) EXPAND(9, 27) EXPAND(10, 54)
}
#else
#include <arm_neon.h>
typedef uint8x16_t vec;
#define LOAD(p) vld1q_u8((const uint8_t *)(p))
#define STORE(p, v) vst1q_u8((uint8_t *)(p), v)
#define FIRST(v) vgetq_lane_u8(v, 0)
#if defined(__linux__)
extern unsigned long getauxval(unsigned long type) __attribute__((weak));
JNI(int32_t, supported)(void *env, void *cls) { return getauxval != NULL && (getauxval(16) & 8) != 0; }
#else
JNI(int32_t, supported)(void *env, void *cls) { return 1; }
#endif
static uint8_t sbox(uint8_t b) { /* all columns alike, so the shift of the rows changes nothing */
    return vgetq_lane_u8(vaeseq_u8(vdupq_n_u8(b), vdupq_n_u8(0)), 0);
}
static void expand(vec *rk, const uint8_t *key) {
    uint8_t w[176];
    uint8_t rcon = 1;
    for (int i = 0; i < 16; i++) w[i] = key[i];
    for (int i = 16; i < 176; i += 4) {
        uint8_t t[4] = {w[i - 4], w[i - 3], w[i - 2], w[i - 1]};
        if (i % 16 == 0) {
            const uint8_t first = t[0];
            t[0] = sbox(t[1]) ^ rcon;
            t[1] = sbox(t[2]);
            t[2] = sbox(t[3]);
            t[3] = sbox(first);
            rcon = (uint8_t)(rcon << 1 ^ (rcon >> 7) * 0x1b);
        }
        for (int j = 0; j < 4; j++) w[i + j] = w[i - 16 + j] ^ t[j];
    }
    for (int r = 0; r < 11; r++) rk[r] = LOAD(w + 16 * r);
}
#endif

/* keys: room for 176 bytes, aligned to 16 */
JNI(void, init)(void *env, void *cls, int64_t keys, int64_t key) {
    expand((vec *)keys, (const uint8_t *)key);
}

/* from: the encrypted bytes, with the 16 before them in front (the key at the start of a stream); to must not overlap them. */
JNI(void, decrypt)(void *env, void *cls, int64_t keys, int64_t from_address, int64_t to_address, int32_t length) {
    const vec *const k = (const vec *)keys;
    const uint8_t *const from = (const uint8_t *)from_address;
    uint8_t *const to = (uint8_t *)to_address;
    for (int32_t i = 0; i < length; i += 8) {
        const int n = length - i < 8 ? length - i : 8;
        uint8_t out[8];
        vec x[8];
        if (n == 8) {
            EACH x[l] = LOAD(from + i + l - 16);
        } else {
            for (int l = 0; l < 8; l++) x[l] = LOAD(from + i + (l < n ? l : 0) - 16); /* nothing behind the end is read */
        }
#if defined(__x86_64__)
        EACH x[l] = _mm_xor_si128(x[l], k[0]);
        _Pragma("GCC unroll 9") for (int r = 1; r < 10; r++) EACH x[l] = _mm_aesenc_si128(x[l], k[r]);
        EACH x[l] = _mm_aesenclast_si128(x[l], k[10]);
#else
        _Pragma("GCC unroll 9") for (int r = 0; r < 9; r++) EACH x[l] = vaesmcq_u8(vaeseq_u8(x[l], k[r]));
        EACH x[l] = veorq_u8(vaeseq_u8(x[l], k[9]), k[10]);
#endif
        EACH out[l] = FIRST(x[l]);
        for (int l = 0; l < n; l++) to[i + l] = out[l] ^ from[i + l];
    }
}
