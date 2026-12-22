package browserjvm.session;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;

/** The project's System.in: bytes arrive as messages from the host. */
final class UserInput extends InputStream {
    private byte[] data = new byte[0];
    private int at;
    private boolean ended;

    synchronized void push(byte[] more) {
        byte[] next = new byte[data.length - at + more.length];
        System.arraycopy(data, at, next, 0, data.length - at);
        System.arraycopy(more, 0, next, data.length - at, more.length);
        data = next;
        at = 0;
        notifyAll();
    }

    /** A new call reads on, even if the input of the last one was ended. */
    synchronized void begin() {
        ended = false;
    }

    synchronized void clear() {
        data = new byte[0];
        at = 0;
        ended = false;
    }

    synchronized void end() {
        ended = true;
        notifyAll();
    }

    @Override
    public synchronized int read() throws IOException {
        byte[] one = new byte[1];
        return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
    }

    @Override
    public synchronized int read(byte[] buffer, int offset, int length) throws IOException {
        java.util.Objects.checkFromIndexSize(offset, length, buffer.length);
        if (length == 0) return 0;
        while (at == data.length && !ended) {
            try {
                wait();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("stopped");
            }
        }
        if (at == data.length) return -1;
        int n = Math.min(length, data.length - at);
        System.arraycopy(data, at, buffer, offset, n);
        at += n;
        return n;
    }

    @Override
    public synchronized int available() {
        return data.length - at;
    }
}
