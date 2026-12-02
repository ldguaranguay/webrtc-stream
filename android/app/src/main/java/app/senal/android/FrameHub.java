package app.senal.android;

/** Último cuadro JPEG de la fuente nativa activa (capturadora USB o lente del teléfono). */
final class FrameHub {
    private final Object lock = new Object();
    private byte[] jpeg;
    private long seq;
    private int rotation;
    private volatile String error;
    private volatile boolean wanted;

    void begin() {
        synchronized (lock) { error = null; wanted = true; jpeg = null; lock.notifyAll(); }
    }

    void end() {
        synchronized (lock) { wanted = false; jpeg = null; lock.notifyAll(); }
    }

    boolean wanted() { return wanted; }
    String error() { return error; }

    void fail(String why) {
        synchronized (lock) { error = why; lock.notifyAll(); }
    }

    void publish(byte[] b, int rot) {
        synchronized (lock) {
            if (!wanted) return;
            jpeg = b;
            rotation = rot;
            seq++;
            lock.notifyAll();
        }
    }

    /** {seq, bytes, rotation} o null si no llegó nada nuevo a tiempo. */
    Object[] await(long after, long timeoutMs) throws InterruptedException {
        long end = System.currentTimeMillis() + timeoutMs;
        synchronized (lock) {
            while ((jpeg == null || seq <= after) && wanted && error == null) {
                long left = end - System.currentTimeMillis();
                if (left <= 0) return null;
                lock.wait(left);
            }
            if (jpeg == null || seq <= after) return null;
            return new Object[]{seq, jpeg, rotation};
        }
    }
}
