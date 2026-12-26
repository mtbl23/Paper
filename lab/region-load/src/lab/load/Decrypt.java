package lab.load;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * What one test client does with the bytes that the server encrypted for it: AES-128-CFB8, 8 blocks at once in native code (native/cfb8_decrypt.c).
 * Only on the thread of the clients. Every byte can be decrypted on its own when the 16 encrypted bytes before it are known, so a client
 * leaves out what it does not look at.
 */
final class Decrypt {
    static final int BEFORE = 16;

    private static native int supported();

    private static native void init(long keys, long key);

    private static native void decrypt(long keys, long from, long to, int length);

    static {
        try {
            final String os = System.getProperty("os.name").startsWith("Mac") ? "macos" : "linux", arch = System.getProperty("os.arch").equals("aarch64") ? "aarch64" : "x86_64";
            final String name = "libcfb8decrypt" + (os.equals("macos") ? ".dylib" : ".so");
            final Path file = Files.createTempFile("cfb8", name);
            try (InputStream in = Decrypt.class.getResourceAsStream("/native/" + os + "-" + arch + "/" + name)) {
                Files.copy(in, file, StandardCopyOption.REPLACE_EXISTING);
                System.load(file.toString());
            } finally {
                Files.delete(file);
            }
            if (supported() == 0) {
                throw new IllegalStateException("the CPU has no AES instructions");
            }
        } catch (final IOException ex) {
            throw new java.io.UncheckedIOException(ex);
        }
    }

    // both live as long as the server
    private final ByteBuf keys = Unpooled.wrappedBuffer(ByteBuffer.allocateDirect(176 + 16));
    private final long keysAddress = this.keys.memoryAddress() + 15 & ~15L;
    final byte[] before; // the last 16 encrypted bytes

    Decrypt(final byte[] key) {
        final ByteBuf copy = Unpooled.wrappedBuffer(ByteBuffer.allocateDirect(16));
        copy.setBytes(0, key);
        init(this.keysAddress, copy.memoryAddress());
        java.lang.ref.Reference.reachabilityFence(copy);
        this.before = key.clone();
    }

    /** The 16 encrypted bytes before {@code from} must be in place. */
    void decrypt(final long from, final long to, final int length) {
        decrypt(this.keysAddress, from, to, length);
    }
}
