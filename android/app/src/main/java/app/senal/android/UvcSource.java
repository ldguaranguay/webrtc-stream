package app.senal.android;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.usb.UsbDevice;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.herohan.uvcapp.CameraException;
import com.herohan.uvcapp.CameraHelper;
import com.herohan.uvcapp.ICameraHelper;
import com.serenegiant.usb.IFrameCallback;
import com.serenegiant.usb.Size;
import com.serenegiant.usb.UVCCamera;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Capturadora USB (UVC) leída directamente por USB host, sin depender de que
 * el teléfono la reconozca como cámara del sistema. Cada cuadro se entrega como
 * JPEG a la interfaz web, que lo convierte en una pista de video normal.
 */
final class UvcSource {
    private static final String TAG = "SenalUvc";
    private static final int FRAME_MJPEG = 7;      // UVC_VS_FRAME_MJPEG
    private static final int JPEG_QUALITY = 88;

    interface Listener { void onDevicesChanged(); }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Listener listener;
    private CameraHelper helper;
    private UsbDevice device;

    private volatile boolean wanted;
    private volatile int reqW = 1920, reqH = 1080, reqFps = 30;
    private volatile String error;
    private volatile boolean opened, deviceOpen;
    private UsbDevice pending;

    // último cuadro listo para la página
    private final Object lock = new Object();
    private byte[] jpeg;
    private long seq;

    private volatile int frameW, frameH, frameFps;
    private volatile boolean probing;      // primer cuadro en modo RAW: ¿llega ya en JPEG?
    private final ExecutorService encoder = Executors.newSingleThreadExecutor();
    private final AtomicBoolean encoding = new AtomicBoolean();
    private byte[] nv21;

    UvcSource(Listener l) { listener = l; }

    void init() {
        if (helper != null) return;
        try {
            helper = new CameraHelper();
            helper.setStateCallback(callback);
        } catch (Throwable t) {
            Log.e(TAG, "init", t);
            helper = null;
        }
    }

    void release() {
        wanted = false;
        if (helper != null) {
            try { helper.release(); } catch (Throwable ignored) { }
            helper = null;
        }
        opened = false;
        deviceOpen = false;
        device = null;
        pending = null;
    }

    /** Capturadoras conectadas ahora mismo. */
    List<UsbDevice> devices() {
        try { return helper != null ? helper.getDeviceList() : null; } catch (Throwable t) { return null; }
    }

    String deviceName() {
        List<UsbDevice> l = devices();
        if (l == null || l.isEmpty()) return null;
        UsbDevice d = l.get(0);
        String n = null;
        try { n = d.getProductName(); } catch (Throwable ignored) { }
        if (n == null || n.trim().isEmpty()) n = "USB";
        return n.trim();
    }

    /** Llamado desde la página: empezar o reconfigurar. Devuelve "" si va bien, o el motivo. */
    String start(int w, int h, int fps) {
        if (helper == null) return "La capturadora USB no está disponible en este teléfono";
        List<UsbDevice> l = devices();
        if (l == null || l.isEmpty()) return "No hay ninguna capturadora USB conectada";
        reqW = w > 0 ? w : 1920; reqH = h > 0 ? h : 1080; reqFps = fps > 0 ? fps : 30;
        error = null;
        wanted = true;
        main.post(() -> {
            if (helper == null) return;
            UsbDevice d = l.get(0);
            if (opened && d.equals(device)) {
                applySize();              // ya abierta: solo cambia resolución si hace falta
            } else if (deviceOpen && d.equals(device)) {
                helper.openCamera();
            } else if (!d.equals(pending)) {
                device = d;
                pending = d;
                helper.selectDevice(d);   // pide permiso USB la primera vez
            }
        });
        return "";
    }

    void stop() {
        wanted = false;
        main.post(() -> {
            if (helper == null) return;
            try { helper.stopPreview(); } catch (Throwable ignored) { }
            try { helper.closeCamera(); } catch (Throwable ignored) { }
            opened = false;
        });
        synchronized (lock) { jpeg = null; lock.notifyAll(); }
    }

    String error() { return error; }
    boolean wanted() { return wanted; }

    /** Espera un cuadro más nuevo que {@code after}. Devuelve {seq, bytes} o null si no llegó a tiempo. */
    Object[] awaitFrame(long after, long timeoutMs) throws InterruptedException {
        long end = System.currentTimeMillis() + timeoutMs;
        synchronized (lock) {
            while ((jpeg == null || seq <= after) && wanted && error == null) {
                long left = end - System.currentTimeMillis();
                if (left <= 0) return null;
                lock.wait(left);
            }
            if (jpeg == null || seq <= after) return null;
            return new Object[]{seq, jpeg};
        }
    }

    // ---------------------------------------------------------------------------------------

    private Size pickSize() {
        List<Size> sizes = null;
        try { sizes = helper.getSupportedSizeList(); } catch (Throwable ignored) { }
        if (sizes == null || sizes.isEmpty()) return null;
        long want = (long) reqW * reqH;
        Size best = null;
        long bestScore = Long.MAX_VALUE;
        for (Size s : sizes) {
            long area = (long) s.width * s.height;
            long score = Math.abs(area - want) + (area > want ? want / 2 : 0); // prefiere no pasarse
            if (s.type != FRAME_MJPEG) score += want * 4;                       // MJPEG cabe en USB 2.0
            if (score < bestScore) { bestScore = score; best = s; }
        }
        if (best == null) return null;
        Size out = best.clone();
        int fps = 0;
        if (out.fpsList != null && !out.fpsList.isEmpty()) {
            for (Integer f : out.fpsList) if (f != null && f <= reqFps && f > fps) fps = f;
            if (fps == 0) for (Integer f : out.fpsList) if (f != null && (fps == 0 || f < fps)) fps = f;
        }
        if (fps > 0) out.fps = fps;
        return out;
    }

    private void applySize() {
        if (helper == null || !opened) return;
        Size s = pickSize();
        Size cur = null;
        try { cur = helper.getPreviewSize(); } catch (Throwable ignored) { }
        if (s != null && (cur == null || cur.width != s.width || cur.height != s.height || cur.fps != s.fps || cur.type != s.type)) {
            try { helper.stopPreview(); } catch (Throwable ignored) { }
            helper.setPreviewSize(s);
            beginFrames(s);
            helper.startPreview();
        }
    }

    private void beginFrames(Size s) {
        if (s != null) { frameW = s.width; frameH = s.height; frameFps = s.fps; }
        // Con MJPEG probamos primero el cuadro tal cual (sin recomprimir). Si no llega en JPEG, pasamos a NV21.
        boolean mjpeg = s == null || s.type == FRAME_MJPEG;
        probing = mjpeg;
        helper.setFrameCallback(frameCallback, mjpeg ? UVCCamera.PIXEL_FORMAT_RAW : UVCCamera.PIXEL_FORMAT_NV21);
    }

    private final IFrameCallback frameCallback = new IFrameCallback() {
        @Override public void onFrame(ByteBuffer buf) {
            if (!wanted || buf == null) return;
            int n = buf.remaining();
            if (probing) {
                if (n > 3 && (buf.get(buf.position()) & 0xff) == 0xFF && (buf.get(buf.position() + 1) & 0xff) == 0xD8) {
                    byte[] b = new byte[n];
                    buf.get(b);
                    publish(b);
                    return;
                }
                probing = false;
                main.post(() -> { if (helper != null && wanted) helper.setFrameCallback(frameCallback, UVCCamera.PIXEL_FORMAT_NV21); });
                return;
            }
            int w = frameW, h = frameH;
            if (w <= 0 || h <= 0 || n < w * h * 3 / 2) return;
            if (!encoding.compareAndSet(false, true)) return;   // el codificador va ocupado: se salta este cuadro
            if (nv21 == null || nv21.length != w * h * 3 / 2) nv21 = new byte[w * h * 3 / 2];
            buf.get(nv21, 0, nv21.length);
            final byte[] src = nv21;
            encoder.execute(() -> {
                try {
                    ByteArrayOutputStream out = new ByteArrayOutputStream(w * h / 4);
                    new YuvImage(src, ImageFormat.NV21, w, h, null).compressToJpeg(new Rect(0, 0, w, h), JPEG_QUALITY, out);
                    publish(out.toByteArray());
                } catch (Throwable t) {
                    Log.w(TAG, "jpeg", t);
                } finally {
                    encoding.set(false);
                }
            });
        }
    };

    private void publish(byte[] b) {
        synchronized (lock) {
            jpeg = b;
            seq++;
            lock.notifyAll();
        }
    }

    private void fail(String why) {
        error = why;
        synchronized (lock) { lock.notifyAll(); }
    }

    private final ICameraHelper.StateCallback callback = new ICameraHelper.StateCallback() {
        @Override public void onAttach(UsbDevice d) { listener.onDevicesChanged(); }

        @Override public void onDeviceOpen(UsbDevice d, boolean isFirstOpen) {
            pending = null;
            deviceOpen = true;
            device = d;
            if (!wanted) return;
            helper.openCamera();
        }

        @Override public void onCameraOpen(UsbDevice d) {
            opened = true;
            if (!wanted) { helper.closeCamera(); return; }
            Size s = pickSize();
            if (s != null) helper.setPreviewSize(s);
            beginFrames(s != null ? s : safePreviewSize());
            helper.startPreview();
        }

        @Override public void onCameraClose(UsbDevice d) { opened = false; }

        @Override public void onDeviceClose(UsbDevice d) { opened = false; deviceOpen = false; }

        @Override public void onDetach(UsbDevice d) {
            if (d != null && d.equals(pending)) pending = null;
            if (device != null && device.equals(d)) { opened = false; deviceOpen = false; }
            if (device != null && device.equals(d)) {
                device = null;
                if (wanted) fail("Se desconectó la capturadora");
            }
            listener.onDevicesChanged();
        }

        @Override public void onCancel(UsbDevice d) {
            pending = null;
            device = null;
            if (wanted) fail("Permiso USB denegado. Vuelve a elegir la capturadora y toca Aceptar");
        }

        @Override public void onError(UsbDevice d, CameraException e) {
            Log.e(TAG, "camera error", e);
            if (wanted) fail("La capturadora no respondió (" + (e != null ? e.getMessage() : "error") + ")");
        }
    };

    private Size safePreviewSize() {
        try { return helper.getPreviewSize(); } catch (Throwable t) { return null; }
    }

    String settingsJson() {
        return "{\"width\":" + frameW + ",\"height\":" + frameH + ",\"fps\":" + frameFps + "}";
    }
}
