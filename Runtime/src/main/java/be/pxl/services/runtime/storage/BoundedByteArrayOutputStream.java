package be.pxl.services.runtime.storage;

import java.io.ByteArrayOutputStream;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * In-memory output stream that enforces a strict byte cap before buffering to prevent OOM
 * crash loops and avoids a second array copy when pre-sized from SFTP {@code stat()}.
 */
final class BoundedByteArrayOutputStream extends ByteArrayOutputStream {

    private final long maxBytes;
    private final Supplier<? extends RuntimeException> overflowExceptionSupplier;
    private long written;

    BoundedByteArrayOutputStream(
            int initialCapacity,
            long maxBytes,
            Supplier<? extends RuntimeException> overflowExceptionSupplier
    ) {
        super(Math.max(0, initialCapacity));
        this.maxBytes = maxBytes;
        this.overflowExceptionSupplier = Objects.requireNonNull(
                overflowExceptionSupplier, "overflowExceptionSupplier must not be null");
    }

    @Override
    public synchronized void write(int b) {
        checkLimit(1);
        super.write(b);
        written++;
    }

    @Override
    public synchronized void write(byte[] b, int off, int len) {
        Objects.checkFromIndexSize(off, len, b.length);
        checkLimit(len);
        super.write(b, off, len);
        written += len;
    }

    synchronized byte[] toExactByteArray() {
        if (count == buf.length) {
            return buf;
        }
        return super.toByteArray();
    }

    private void checkLimit(int incomingBytes) {
        if (incomingBytes > maxBytes - written) {
            throw overflowExceptionSupplier.get();
        }
    }
}
