package io.papermc.paper.network;

import com.velocitypowered.natives.encryption.VelocityCipher;
import com.velocitypowered.natives.util.BufferPreference;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.UnpooledByteBufAllocator;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.atomic.LongAdder;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.IvParameterSpec;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The encryption of the protocol (AES-128-CFB8) for several connections in one call, with the AES instructions of the CPU. The bytes are those of
 * every other implementation. The native code is in src/main/native/cipher-lanes. Without it, or when the CPU has no AES instructions, the server
 * uses Velocity's cipher as before.
 * <p>
 * {@code -Dopt.cipherLanes.off=true} uses Velocity's cipher, {@code -Dopt.cipherLanes.check=true} compares every byte with javax.crypto.
 */
public final class CipherLanes {
    static final boolean CHECK = Boolean.getBoolean("opt.cipherLanes.check");
    static final int ROW_BYTES = 24; // address of the stream, address of the data, length

    private static final Logger LOGGER = LoggerFactory.getLogger(CipherLanes.class);
    static final LongAdder CALLS = new LongAdder(), STREAMS = new LongAdder(), BYTES = new LongAdder();

    private static final @Nullable String UNAVAILABLE = load(); // null when it can be used

    private CipherLanes() {
    }

    public static boolean isAvailable() {
        return UNAVAILABLE == null;
    }

    /** For the log. */
    public static String describe() {
        return UNAVAILABLE == null ? "AES instructions, several players at once" : "one player at a time (" + UNAVAILABLE + ")";
    }

    /** Calls of the native code for batches, the connections in them and their bytes, since the start. */
    public static String statistics() {
        return "calls " + CALLS.sum() + ", streams " + STREAMS.sum() + ", bytes " + BYTES.sum();
    }

    private static native int supported0();

    private static native int streamBytes0();

    private static native void init0(long stream, long key, long iv);

    private static native void encrypt0(long rows, int count);

    /** The rows of one stream follow one another. */
    static void encrypt(final long rows, final int count) {
        encrypt0(rows, count);
    }

    private static @Nullable String load() {
        if (Boolean.getBoolean("opt.cipherLanes.off")) {
            return "switched off";
        }
        final String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        final String arch = switch (System.getProperty("os.arch", "")) {
            case "amd64", "x86_64" -> "x86_64";
            case "aarch64", "arm64" -> "aarch64";
            default -> null;
        };
        final String platform = arch == null ? null : os.equals("linux") ? "linux-" + arch + "/libcipherlanes.so"
            : os.startsWith("mac") && arch.equals("aarch64") ? "macos-aarch64/libcipherlanes.dylib" : null;
        if (platform == null) {
            return "no native code for this system";
        }
        try {
            final Path file = Files.createTempFile("cipherlanes", platform.substring(platform.lastIndexOf('.')));
            try (InputStream in = CipherLanes.class.getResourceAsStream("/native/cipher-lanes/" + platform)) {
                if (in == null) {
                    return "native code not in the jar";
                }
                try (OutputStream out = Files.newOutputStream(file, StandardOpenOption.WRITE)) { // the file made above, which only this user can write
                    in.transferTo(out);
                }
                System.load(file.toAbsolutePath().toString());
            } finally {
                Files.deleteIfExists(file); // it stays loaded
            }
            if (supported0() == 0) {
                return "the CPU has no AES instructions";
            }
            if (streamBytes0() != Stream.STATE_BYTES) {
                return "native code of another version";
            }
            return selfTest() ? null : "wrong result in the test at the start";
        } catch (final IOException | GeneralSecurityException | RuntimeException | LinkageError ex) {
            LOGGER.warn("Cannot load the native code for encryption, using the usual one", ex);
            return "native code could not be loaded";
        }
    }

    private static boolean selfTest() throws GeneralSecurityException {
        final int streams = 11;
        final Stream[] ciphers = new Stream[streams];
        final ByteBuf data = UnpooledByteBufAllocator.DEFAULT.directBuffer(), rows = UnpooledByteBufAllocator.DEFAULT.directBuffer();
        try {
            if (!data.hasMemoryAddress()) {
                return false;
            }
            final byte[][] expected = new byte[streams][];
            int size = 0;
            for (int i = 0; i < streams; ++i) {
                final byte[] key = new byte[16];
                final byte[] text = new byte[7 + 13 * i];
                for (int j = 0; j < 16; ++j) {
                    key[j] = (byte)(31 * i + 7 * j + 1);
                }
                for (int j = 0; j < text.length; ++j) {
                    text[j] = (byte)(i ^ 5 * j);
                }
                ciphers[i] = new Stream(key, key);
                expected[i] = javaCipher(key, key).update(text);
                data.writeBytes(text);
                size += text.length;
            }
            long address = data.memoryAddress();
            for (int i = 0; i < streams; ++i) {
                rows.writeLongLE(ciphers[i].address()).writeLongLE(address).writeLongLE(expected[i].length);
                address += expected[i].length;
            }
            encrypt(rows.memoryAddress(), streams);
            for (final byte[] bytes : expected) {
                final byte[] actual = new byte[bytes.length];
                data.readBytes(actual);
                if (!Arrays.equals(bytes, actual)) {
                    return false;
                }
            }
            return data.readerIndex() == size;
        } finally {
            data.release();
            rows.release();
            for (final Stream cipher : ciphers) {
                if (cipher != null) {
                    cipher.close();
                }
            }
        }
    }

    private static Cipher javaCipher(final byte[] key, final byte[] iv) throws GeneralSecurityException {
        final Cipher cipher = Cipher.getInstance("AES/CFB8/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new javax.crypto.spec.SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        return cipher;
    }

    /** Null when the usual cipher has to be used. */
    public static @Nullable VelocityCipher forEncryption(final SecretKey key) throws GeneralSecurityException {
        final byte[] bytes = isAvailable() ? key.getEncoded() : null;
        return bytes != null && bytes.length == 16 ? new Stream(bytes, bytes) : null;
    }

    /** The encryption of one connection. Used by one thread at a time. {@link #process} encrypts one buffer alone. */
    static final class Stream implements VelocityCipher {
        static final int STATE_BYTES = 192;

        private final ByteBuf state; // the keys and the last 16 bytes, then one row for process
        private final @Nullable Cipher check;
        private boolean closed;

        /** 16 bytes each; the protocol uses the same for both. */
        Stream(final byte[] key, final byte[] iv) throws GeneralSecurityException {
            this.check = CHECK ? javaCipher(key, iv) : null;
            this.state = UnpooledByteBufAllocator.DEFAULT.directBuffer(STATE_BYTES + ROW_BYTES, STATE_BYTES + ROW_BYTES);
            final long address = this.state.memoryAddress();
            this.state.setBytes(STATE_BYTES - 16, iv).setBytes(0, key);
            init0(address, address, address + STATE_BYTES - 16); // reads both before it writes
        }

        long address() {
            if (this.closed) {
                throw new IllegalStateException("Cipher is closed");
            }
            return this.state.memoryAddress();
        }

        /** With the check: what the next bytes of the stream have to be. */
        byte @Nullable [] expect(final ByteBuf text) {
            if (this.check == null) {
                return null;
            }
            final byte[] bytes = new byte[text.readableBytes()];
            text.getBytes(text.readerIndex(), bytes);
            final byte[] expected = this.check.update(bytes);
            return expected == null ? new byte[0] : expected;
        }

        static void compare(final byte[] expected, final ByteBuf actual) {
            io.papermc.paper.optcheck.OptCheck.count("cipherLanes");
            final byte[] bytes = new byte[actual.readableBytes()];
            actual.getBytes(actual.readerIndex(), bytes);
            final int at = Arrays.mismatch(expected, bytes);
            if (at >= 0) {
                io.papermc.paper.optcheck.OptCheck.fail("cipherLanes", "byte " + at + " of " + expected.length);
            }
        }

        @Override
        public void process(final ByteBuf buffer) {
            final long address = this.address();
            final byte[] expected = this.expect(buffer);
            this.state.setLongLE(STATE_BYTES, address);
            this.state.setLongLE(STATE_BYTES + 8, buffer.memoryAddress() + buffer.readerIndex());
            this.state.setLongLE(STATE_BYTES + 16, buffer.readableBytes());
            encrypt(address + STATE_BYTES, 1);
            if (expected != null) {
                compare(expected, buffer);
            }
        }

        @Override
        public BufferPreference preferredBufferType() {
            return BufferPreference.DIRECT_REQUIRED;
        }

        @Override
        public void close() {
            if (!this.closed) {
                this.closed = true;
                this.state.setZero(0, STATE_BYTES);
                this.state.release();
            }
        }
    }
}
