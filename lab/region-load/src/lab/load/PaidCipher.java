package lab.load;

import com.velocitypowered.natives.encryption.VelocityCipher;
import com.velocitypowered.natives.util.BufferPreference;
import com.velocitypowered.natives.util.Natives;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.security.GeneralSecurityException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.spec.SecretKeySpec;

/**
 * The server's own cipher, so that the network threads pay for encryption as with online-mode players, but the result is thrown away and
 * the bytes go out as they were. The client ends then need no decryption, whose cost would land on the machine under test.
 * One copy more than the real thing. Used by one network thread at a time.
 */
final class PaidCipher implements VelocityCipher {
    static final AtomicLong BYTES = new AtomicLong();
    private static final int CHUNK = 1 << 16;

    private final VelocityCipher real;
    private final ByteBuf scratch;

    PaidCipher() throws GeneralSecurityException {
        final byte[] key = new byte[16];
        ThreadLocalRandom.current().nextBytes(key);
        this.real = Natives.cipher.get().forEncryption(new SecretKeySpec(key, "AES"));
        this.scratch = this.real.preferredBufferType() == BufferPreference.HEAP_REQUIRED ? Unpooled.buffer(CHUNK) : Unpooled.directBuffer(CHUNK);
    }

    @Override
    public void process(final ByteBuf source) {
        final int end = source.writerIndex();
        for (int at = source.readerIndex(); at < end; at += CHUNK) {
            this.scratch.clear().writeBytes(source, at, Math.min(CHUNK, end - at));
            this.real.process(this.scratch);
        }
        BYTES.addAndGet(source.readableBytes());
    }

    @Override
    public BufferPreference preferredBufferType() {
        return this.real.preferredBufferType();
    }

    @Override
    public void close() {
        this.real.close();
        this.scratch.release();
    }
}
