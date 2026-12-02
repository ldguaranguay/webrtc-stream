package app.senal.android;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.util.SizeF;
import android.view.Surface;
import android.view.WindowManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;

/**
 * Lentes que Android no le enseña al navegador (gran angular, teleobjetivo detrás de una
 * cámara "lógica"). Se abren con Camera2 y cada cuadro sale en JPEG hacia la página.
 */
final class CamSource {
    private static final String TAG = "SenalCam";

    private final Context ctx;
    private final CameraManager cm;
    private final FrameHub hub;
    private HandlerThread thread;
    private Handler bg;

    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader reader;
    private volatile boolean active;
    private int gen;

    private String camId, physId;
    private float zoom;
    private int sensorOrientation;
    private boolean front;
    private volatile int rotation;
    private boolean yuv;
    private byte[] nv21;

    CamSource(Context c, FrameHub h) {
        ctx = c.getApplicationContext();
        cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
        hub = h;
    }

    private void ensureThread() {
        if (thread == null) {
            thread = new HandlerThread("SenalCam");
            thread.start();
            bg = new Handler(thread.getLooper());
        }
    }

    // ------------------------------------------------------------------ catálogo de cámaras

    /** Distancia focal equivalente en 35 mm: sirve para saber si es gran angular, principal o tele. */
    private static float eqFocal(CameraCharacteristics c) {
        float[] f = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        SizeF s = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (f == null || f.length == 0 || s == null || s.getWidth() <= 0) return 0;
        float min = f[0];
        for (float x : f) min = Math.min(min, x);
        double diag = Math.hypot(s.getWidth(), s.getHeight());
        return (float) (min * 43.27 / diag);
    }

    private static String fmt(float r) {
        float x = Math.round(r * 10f) / 10f;
        String t = (x == (int) x) ? String.valueOf((int) x) : String.valueOf(x);
        return t.replace('.', ',') + "×";
    }

    private static String kindOf(float eq, float mainEq) {
        if (eq <= 0 || mainEq <= 0) return "main";
        float r = eq / mainEq;
        if (r < 0.8f) return "wide";
        if (r > 1.5f) return "tele";
        return "main";
    }

    /**
     * JSON con: system → nombre para cada cámara que ya ve el navegador (por id),
     * extra → lentes adicionales que abrimos nosotros.
     */
    String catalog() {
        JSONObject out = new JSONObject();
        JSONObject system = new JSONObject();
        JSONArray extra = new JSONArray();
        try {
            String[] ids = cm.getCameraIdList();
            // Cámara trasera principal: la primera trasera (suele ser la lógica "0")
            String mainId = null;
            float mainEq = 0;
            for (String id : ids) {
                CameraCharacteristics c = cm.getCameraCharacteristics(id);
                Integer f = c.get(CameraCharacteristics.LENS_FACING);
                if (f != null && f == CameraCharacteristics.LENS_FACING_BACK) { mainId = id; mainEq = eqFocal(c); break; }
            }
            Set<String> covered = new HashSet<>();   // "wide", "tele:3,0×"... ya visibles
            int backN = 0, frontN = 0;
            for (String id : ids) {
                CameraCharacteristics c = cm.getCameraCharacteristics(id);
                Integer f = c.get(CameraCharacteristics.LENS_FACING);
                String name;
                if (f != null && f == CameraCharacteristics.LENS_FACING_FRONT) {
                    name = ++frontN == 1 ? "Frontal" : "Frontal " + frontN;
                } else if (f != null && f == CameraCharacteristics.LENS_FACING_EXTERNAL) {
                    name = "Cámara externa";
                } else {
                    float eq = eqFocal(c);
                    String k = id.equals(mainId) ? "main" : kindOf(eq, mainEq);
                    if (k.equals("wide")) { name = "Trasera · Gran angular " + fmt(eq / mainEq); covered.add("wide"); }
                    else if (k.equals("tele")) { name = "Trasera · Teleobjetivo " + fmt(eq / mainEq); covered.add("tele:" + fmt(eq / mainEq)); }
                    else name = ++backN == 1 ? "Trasera" : "Trasera " + backN;
                }
                system.put(id, name);
            }

            if (mainId != null) {
                CameraCharacteristics mc = cm.getCameraCharacteristics(mainId);
                Range<Float> zr = null;
                if (Build.VERSION.SDK_INT >= 30) zr = mc.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
                List<Object[]> lenses = new ArrayList<>();   // {physId, eq}
                if (Build.VERSION.SDK_INT >= 28) {
                    for (String p : mc.getPhysicalCameraIds()) {
                        try { lenses.add(new Object[]{p, eqFocal(cm.getCameraCharacteristics(p))}); } catch (Exception ignored) { }
                    }
                }
                // Cámaras ocultas: algunos fabricantes dejan abrir ids que no salen en la lista
                Set<String> listed = new HashSet<>();
                Collections.addAll(listed, ids);
                for (int i = 0; i < 10; i++) {
                    String id = String.valueOf(i);
                    if (listed.contains(id)) continue;
                    boolean isPhys = false;
                    for (Object[] l : lenses) if (id.equals(l[0])) isPhys = true;
                    if (isPhys) continue;
                    try {
                        CameraCharacteristics c = cm.getCameraCharacteristics(id);
                        Integer f = c.get(CameraCharacteristics.LENS_FACING);
                        if (f != null && f == CameraCharacteristics.LENS_FACING_BACK)
                            lenses.add(new Object[]{"#" + id, eqFocal(c)});
                    } catch (Exception ignored) { }
                }

                // Gran angular
                if (!covered.contains("wide")) {
                    Object[] wide = null;
                    for (Object[] l : lenses) if (kindOf((Float) l[1], mainEq).equals("wide") && (wide == null || (Float) l[1] < (Float) wide[1])) wide = l;
                    if (zr != null && zr.getLower() < 0.95f) {
                        addExtra(extra, mainId + "||" + zr.getLower(), "Trasera · Gran angular " + fmt(zr.getLower()));
                    } else if (wide != null) {
                        addExtra(extra, lensSpec(mainId, (String) wide[0]), "Trasera · Gran angular " + fmt((Float) wide[1] / mainEq));
                    }
                }
                // Teleobjetivos
                Set<String> done = new HashSet<>();
                for (Object[] l : lenses) {
                    float eq = (Float) l[1];
                    if (!kindOf(eq, mainEq).equals("tele")) continue;
                    float ratio = eq / mainEq;
                    String key = "tele:" + fmt(ratio);
                    if (covered.contains(key) || done.contains(key)) continue;
                    done.add(key);
                    if (zr != null && zr.getUpper() >= ratio - 0.05f && !((String) l[0]).startsWith("#")) {
                        addExtra(extra, mainId + "||" + ratio, "Trasera · Teleobjetivo " + fmt(ratio));
                    } else {
                        addExtra(extra, lensSpec(mainId, (String) l[0]), "Trasera · Teleobjetivo " + fmt(ratio));
                    }
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "catalog", e);
        }
        try {
            out.put("system", system); out.put("extra", extra);
            JSONArray order = new JSONArray();
            for (String id : cm.getCameraIdList()) order.put(id);
            out.put("ids", order);
        } catch (Exception ignored) { }
        return out.toString();
    }

    private static String lensSpec(String logical, String phys) {
        return phys.startsWith("#") ? phys.substring(1) + "||" : logical + "|" + phys + "|";
    }

    private static void addExtra(JSONArray a, String spec, String label) throws Exception {
        JSONObject o = new JSONObject();
        o.put("spec", spec);
        o.put("label", label);
        a.put(o);
    }

    // ------------------------------------------------------------------ captura

    /** spec = "idLógico|idFísico|zoom". Devuelve "" si arranca, o el motivo. */
    String start(String spec, int w, int h, int fps) {
        String[] p = (spec + "||").split("\\|", -1);
        String id = p[0], phys = p[1].isEmpty() ? null : p[1];
        float z = 0;
        try { if (!p[2].isEmpty()) z = Float.parseFloat(p[2]); } catch (Exception ignored) { }
        ensureThread();
        final float zz = z;
        hub.begin();
        active = true;
        final int my = ++gen;
        bg.post(() -> open(my, id, phys, zz, w > 0 ? w : 1920, h > 0 ? h : 1080, fps > 0 ? fps : 30));
        return "";
    }

    void stop() {
        active = false;
        final int my = ++gen;
        if (bg != null) bg.post(() -> { if (my == gen) closeAll(); });
    }

    void updateRotation() { rotation = computeRotation(); }

    private int computeRotation() {
        int disp = 0;
        try {
            WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            switch (wm.getDefaultDisplay().getRotation()) {
                case Surface.ROTATION_90: disp = 90; break;
                case Surface.ROTATION_180: disp = 180; break;
                case Surface.ROTATION_270: disp = 270; break;
                default: disp = 0;
            }
        } catch (Exception ignored) { }
        return front ? (sensorOrientation + disp) % 360 : (sensorOrientation - disp + 360) % 360;
    }

    private void closeAll() {
        try { if (session != null) session.close(); } catch (Exception ignored) { }
        session = null;
        try { if (device != null) device.close(); } catch (Exception ignored) { }
        device = null;
        try { if (reader != null) reader.close(); } catch (Exception ignored) { }
        reader = null;
    }

    @SuppressLint("MissingPermission")
    private void open(int my, String id, String phys, float z, int w, int h, int fps) {
        if (my != gen) return;
        closeAll();
        camId = id; physId = phys; zoom = z;
        try {
            CameraCharacteristics lc = cm.getCameraCharacteristics(id);
            CameraCharacteristics sc = phys != null ? cm.getCameraCharacteristics(phys) : lc;
            Integer so = sc.get(CameraCharacteristics.SENSOR_ORIENTATION);
            sensorOrientation = so == null ? 90 : so;
            Integer f = lc.get(CameraCharacteristics.LENS_FACING);
            front = f != null && f == CameraCharacteristics.LENS_FACING_FRONT;
            rotation = computeRotation();

            StreamConfigurationMap map = null;
            if (phys != null && Build.VERSION.SDK_INT >= 28) map = sc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if (map == null) map = lc.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            long frameNs = 1_000_000_000L / Math.max(1, fps);
            Size best = pick(map, ImageFormat.JPEG, w, h, frameNs);
            yuv = false;
            if (best == null || (long) best.getWidth() * best.getHeight() < 1280L * 720 && (long) w * h >= 1280L * 720) {
                Size y = pick(map, ImageFormat.YUV_420_888, Math.min(w, 1920), Math.min(h, 1080), frameNs);
                if (y != null) { best = y; yuv = true; }
            }
            if (best == null) { hub.fail("Esta lente no ofrece video compatible"); return; }

            reader = ImageReader.newInstance(best.getWidth(), best.getHeight(), yuv ? ImageFormat.YUV_420_888 : ImageFormat.JPEG, 3);
            reader.setOnImageAvailableListener(this::onImage, bg);
            final Range<Integer> fpsRange = pickFps(lc.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES), fps);

            cm.openCamera(id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice d) {
                    if (my != gen) { d.close(); return; }
                    device = d;
                    try { createSession(my, fpsRange); } catch (Exception e) { Log.e(TAG, "session", e); hub.fail("No se pudo iniciar esta lente"); }
                }
                @Override public void onDisconnected(CameraDevice d) {
                    d.close();
                    if (my == gen && active) hub.fail("Otra app tomó la cámara");
                }
                @Override public void onError(CameraDevice d, int error) {
                    d.close();
                    if (my == gen && active) hub.fail("La cámara dio un error (" + error + ")");
                }
            }, bg);
        } catch (SecurityException e) {
            hub.fail("Falta el permiso de cámara");
        } catch (Exception e) {
            Log.e(TAG, "open", e);
            hub.fail("No se pudo abrir esta lente");
        }
    }

    private void createSession(int my, Range<Integer> fpsRange) throws CameraAccessException {
        Surface s = reader.getSurface();
        CameraCaptureSession.StateCallback cb = new CameraCaptureSession.StateCallback() {
            @Override public void onConfigured(CameraCaptureSession cs) {
                if (my != gen || device == null) { cs.close(); return; }
                session = cs;
                try {
                    CaptureRequest.Builder b = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                    b.addTarget(s);
                    if (fpsRange != null) b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange);
                    b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
                    b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
                    if (!yuv) b.set(CaptureRequest.JPEG_QUALITY, (byte) 90);
                    if (zoom > 0 && Build.VERSION.SDK_INT >= 30) b.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom);
                    cs.setRepeatingRequest(b.build(), null, bg);
                } catch (Exception e) {
                    Log.e(TAG, "repeat", e);
                    hub.fail("No se pudo iniciar esta lente");
                }
            }
            @Override public void onConfigureFailed(CameraCaptureSession cs) {
                if (my == gen) hub.fail("El teléfono no deja abrir esta lente por separado");
            }
        };
        if (physId != null && Build.VERSION.SDK_INT >= 28) {
            OutputConfiguration oc = new OutputConfiguration(s);
            oc.setPhysicalCameraId(physId);
            List<OutputConfiguration> outs = new ArrayList<>();
            outs.add(oc);
            Executor ex = r -> bg.post(r);
            device.createCaptureSession(new SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outs, ex, cb));
        } else {
            List<Surface> outs = new ArrayList<>();
            outs.add(s);
            device.createCaptureSession(outs, cb, bg);
        }
    }

    private static Size pick(StreamConfigurationMap map, int format, int w, int h, long frameNs) {
        if (map == null) return null;
        Size[] sizes = map.getOutputSizes(format);
        if (sizes == null) return null;
        long want = (long) w * h;
        Size best = null;
        long bestScore = Long.MAX_VALUE;
        for (Size s : sizes) {
            long area = (long) s.getWidth() * s.getHeight();
            if (area > 3840L * 2160) continue;
            long score = Math.abs(area - want) + (area > want ? want / 2 : 0);
            long d = 0;
            try { d = map.getOutputMinFrameDuration(format, s); } catch (Exception ignored) { }
            if (d > frameNs * 1.05) score += want * 8;               // no alcanza los fps pedidos
            if (s.getWidth() * 9 != s.getHeight() * 16) score += want / 4; // prefiere 16:9
            if (score < bestScore) { bestScore = score; best = s; }
        }
        if (best != null) {
            long d = 0;
            try { d = map.getOutputMinFrameDuration(format, best); } catch (Exception ignored) { }
            if (d > frameNs * 2.2) return null;   // demasiado lento para video
        }
        return best;
    }

    private static Range<Integer> pickFps(Range<Integer>[] ranges, int fps) {
        if (ranges == null) return null;
        Range<Integer> best = null;
        for (Range<Integer> r : ranges) {
            if (r.getUpper() != fps) continue;
            if (best == null || r.getLower() > best.getLower()) best = r;   // fps fijos = movimiento parejo
        }
        if (best == null) for (Range<Integer> r : ranges) if (r.contains(fps) && (best == null || r.getLower() > best.getLower())) best = r;
        return best;
    }

    private void onImage(ImageReader r) {
        Image img = null;
        try {
            img = r.acquireLatestImage();
            if (img == null || !active) return;
            byte[] out;
            if (!yuv) {
                ByteBuffer b = img.getPlanes()[0].getBuffer();
                out = new byte[b.remaining()];
                b.get(out);
            } else {
                int w = img.getWidth(), h = img.getHeight();
                toNv21(img, w, h);
                ByteArrayOutputStream bo = new ByteArrayOutputStream(w * h / 4);
                new YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(new Rect(0, 0, w, h), 88, bo);
                out = bo.toByteArray();
            }
            hub.publish(out, rotation);
        } catch (Exception e) {
            Log.w(TAG, "frame", e);
        } finally {
            if (img != null) img.close();
        }
    }

    private void toNv21(Image img, int w, int h) {
        int size = w * h * 3 / 2;
        if (nv21 == null || nv21.length != size) nv21 = new byte[size];
        Image.Plane[] p = img.getPlanes();
        ByteBuffer y = p[0].getBuffer();
        int yRow = p[0].getRowStride();
        int pos = 0;
        for (int row = 0; row < h; row++) {
            y.position(row * yRow);
            y.get(nv21, pos, w);
            pos += w;
        }
        ByteBuffer u = p[1].getBuffer(), v = p[2].getBuffer();
        int cRow = p[1].getRowStride(), cPix = p[1].getPixelStride();
        int cw = w / 2, ch = h / 2;
        byte[] urow = new byte[cRow], vrow = new byte[cRow];
        for (int row = 0; row < ch; row++) {
            int off = row * cRow;
            int len = Math.min(cRow, u.capacity() - off);
            u.position(off); u.get(urow, 0, Math.min(len, u.remaining()));
            len = Math.min(cRow, v.capacity() - off);
            v.position(off); v.get(vrow, 0, Math.min(len, v.remaining()));
            for (int col = 0; col < cw; col++) {
                nv21[pos++] = vrow[col * cPix];
                nv21[pos++] = urow[col * cPix];
            }
        }
    }
}
