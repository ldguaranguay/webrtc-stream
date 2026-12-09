package app.senal.android;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.webkit.WebViewAssetLoader;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class MainActivity extends Activity implements UvcSource.Listener {
    private static final String TAG = "Senal";
    private static final String HOST = "appassets.androidplatform.net";
    private static final String START_URL = "https://" + HOST + "/assets/senal/index.html";
    /** Enlace público del visor (el mismo ver.html de la versión web). */
    static final String VIEWER_BASE = "https://raw.githack.com/ldguaranguay/webrtc-stream/main/senal/ver.html";
    private static final int REQ_PERMS = 7;

    private FrameLayout root;
    private WebView web;
    private View customView;
    private WebChromeClient.CustomViewCallback customCallback;
    private PermissionRequest pendingWebPermission;
    private WebViewAssetLoader assets;
    private UvcSource uvc;
    private CamSource cam;
    private final FrameHub hub = new FrameHub();
    private String activeNative;
    private final RtmpPublisher rtmp = new RtmpPublisher();
    private final AacEncoder aac = new AacEncoder(rtmp);
    private String shim;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        web = new WebView(this);
        web.setBackgroundColor(Color.BLACK);
        root.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        // La interfaz queda dentro de la zona segura (barra de estado, muesca y barra de navegación).
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            if (customView == null) {
                Insets i = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
                web.setPadding(0, 0, 0, 0);
                ((FrameLayout.LayoutParams) web.getLayoutParams()).setMargins(i.left, i.top, i.right, i.bottom);
                web.requestLayout();
            }
            return WindowInsetsCompat.CONSUMED;
        });

        shim = readAsset("senal-android.js");
        uvc = new UvcSource(this, hub);
        uvc.init();
        cam = new CamSource(this, hub);

        assets = new WebViewAssetLoader.Builder()
                .setDomain(HOST)
                .addPathHandler("/assets/", new WebViewAssetLoader.AssetsPathHandler(this))
                .build();

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setUserAgentString(s.getUserAgentString() + " SenalAndroid/" + BuildConfigLite.VERSION);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) s.setForceDark(WebSettings.FORCE_DARK_OFF);

        web.addJavascriptInterface(new Bridge(), "SenalNative");
        web.setWebViewClient(new Client());
        web.setWebChromeClient(new Chrome());
        WebView.setWebContentsDebuggingEnabled(true);

        askRuntimePermissions();

        if (state != null) web.restoreState(state);
        else web.loadUrl(START_URL);
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        onDevicesChanged();   // llegó una capturadora USB
    }

    @Override public void onConfigurationChanged(android.content.res.Configuration c) {
        super.onConfigurationChanged(c);
        if (cam != null) cam.updateRotation();
    }

    @Override protected void onDestroy() {
        aac.stop();
        rtmp.stop();
        if (cam != null) cam.stop();
        if (uvc != null) uvc.release();
        if (web != null) { web.destroy(); }
        super.onDestroy();
    }

    @Override public void onBackPressed() {
        if (customView != null) { hideCustom(); return; }
        // No cerramos la app para no cortar una transmisión por accidente.
        moveTaskToBack(true);
    }

    @Override public void onDevicesChanged() {
        runOnUiThread(() -> { if (web != null) web.evaluateJavascript("window.__senalDevChange&&window.__senalDevChange()", null); });
    }

    // ---------------------------------------------------------------- permisos

    private void askRuntimePermissions() {
        if (Build.VERSION.SDK_INT < 23) return;
        List<String> need = new ArrayList<>();
        for (String p : new String[]{Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO})
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) need.add(p);
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), REQ_PERMS);
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == REQ_PERMS && pendingWebPermission != null) {
            grantWeb(pendingWebPermission);
            pendingWebPermission = null;
        }
        onDevicesChanged();
    }

    private void grantWeb(PermissionRequest r) {
        List<String> ok = new ArrayList<>();
        for (String res : r.getResources()) {
            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(res) && has(Manifest.permission.CAMERA)) ok.add(res);
            else if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(res) && has(Manifest.permission.RECORD_AUDIO)) ok.add(res);
        }
        if (ok.isEmpty()) r.deny(); else r.grant(ok.toArray(new String[0]));
    }

    private boolean has(String p) {
        return Build.VERSION.SDK_INT < 23 || checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
    }

    // ---------------------------------------------------------------- pantalla completa

    private void showCustom(View v, WebChromeClient.CustomViewCallback cb) {
        if (customView != null) { cb.onCustomViewHidden(); return; }
        customView = v;
        customCallback = cb;
        root.addView(v, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        WindowInsetsControllerCompat c = WindowCompat.getInsetsController(getWindow(), root);
        c.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        c.hide(WindowInsetsCompat.Type.systemBars());
    }

    private void hideCustom() {
        if (customView == null) return;
        root.removeView(customView);
        customView = null;
        WindowCompat.getInsetsController(getWindow(), root).show(WindowInsetsCompat.Type.systemBars());
        if (customCallback != null) customCallback.onCustomViewHidden();
        customCallback = null;
        ViewCompat.requestApplyInsets(root);
    }

    // ---------------------------------------------------------------- web

    private final class Chrome extends WebChromeClient {
        @Override public void onPermissionRequest(PermissionRequest r) {
            runOnUiThread(() -> {
                boolean missing = false;
                for (String res : r.getResources()) {
                    if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(res) && !has(Manifest.permission.CAMERA)) missing = true;
                    if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(res) && !has(Manifest.permission.RECORD_AUDIO)) missing = true;
                }
                if (missing && Build.VERSION.SDK_INT >= 23) {
                    if (pendingWebPermission != null) pendingWebPermission.deny();
                    pendingWebPermission = r;
                    requestPermissions(new String[]{Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO}, REQ_PERMS);
                } else grantWeb(r);
            });
        }

        @Override public void onShowCustomView(View view, CustomViewCallback callback) { showCustom(view, callback); }

        @Override public void onHideCustomView() { hideCustom(); }

        @Override public boolean onConsoleMessage(ConsoleMessage m) {
            Log.d(TAG, m.message() + " (" + m.sourceId() + ":" + m.lineNumber() + ")");
            return true;
        }
    }

    private final class Client extends WebViewClient {
        @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
            Uri u = req.getUrl();
            if (!HOST.equals(u.getHost())) return null;
            String path = u.getPath() == null ? "" : u.getPath();
            if (path.equals("/__uvc/frame")) return uvcFrame(u);
            if (path.equals("/assets/senal/") || path.equals("/assets/senal/index.html")) return indexWithShim();
            return assets.shouldInterceptRequest(u);
        }

        @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
            Uri u = req.getUrl();
            if (HOST.equals(u.getHost())) return false;
            try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }
            return true;
        }
    }

    private WebResourceResponse indexWithShim() {
        String html = readAsset("senal/index.html");
        if (html == null) return null;
        String tag = "<script>" + (shim == null ? "" : shim) + "</script>";
        int i = html.indexOf("<head>");
        html = i >= 0 ? html.substring(0, i + 6) + tag + html.substring(i + 6) : tag + html;
        WebResourceResponse r = new WebResourceResponse("text/html", "utf-8",
                new ByteArrayInputStream(html.getBytes(StandardCharsets.UTF_8)));
        Map<String, String> h = new HashMap<>();
        h.put("Cache-Control", "no-store");
        r.setResponseHeaders(h);
        return r;
    }

    /** Sondeo largo: entrega el siguiente cuadro JPEG de la capturadora USB. */
    private WebResourceResponse uvcFrame(Uri u) {
        long after = 0;
        try { after = Long.parseLong(u.getQueryParameter("after")); } catch (Exception ignored) { }
        Map<String, String> h = new HashMap<>();
        h.put("Cache-Control", "no-store");
        try {
            Object[] f = hub.await(after, 1000);
            String err = hub.error();
            if (f == null) {
                if (err != null || !hub.wanted()) {
                    return new WebResourceResponse("text/plain", "utf-8", 410, "Gone", h,
                            new ByteArrayInputStream((err != null ? err : "Capturadora detenida").getBytes(StandardCharsets.UTF_8)));
                }
                return new WebResourceResponse("text/plain", "utf-8", 204, "No Content", h, new ByteArrayInputStream(new byte[0]));
            }
            h.put("X-Seq", String.valueOf(f[0]));
            h.put("X-Rot", String.valueOf(f[2]));
            return new WebResourceResponse("image/jpeg", null, 200, "OK", h, new ByteArrayInputStream((byte[]) f[1]));
        } catch (InterruptedException e) {
            return new WebResourceResponse("text/plain", "utf-8", 204, "No Content", h, new ByteArrayInputStream(new byte[0]));
        }
    }

    private String readAsset(String name) {
        try (InputStream in = getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[16384];
            int n;
            while ((n = in.read(b)) > 0) out.write(b, 0, n);
            return out.toString("UTF-8");
        } catch (Exception e) {
            Log.e(TAG, "asset " + name, e);
            return null;
        }
    }

    /** Lo que la página puede pedirle al teléfono. */
    private final class Bridge {
        @JavascriptInterface public String viewerBase() { return VIEWER_BASE; }

        @JavascriptInterface public String version() { return BuildConfigLite.VERSION; }

        @JavascriptInterface public String uvcInfo() {
            String n = uvc.deviceName();
            return n == null ? "{\"present\":false}" : "{\"present\":true,\"name\":" + jsonStr(n) + "}";
        }

        @JavascriptInterface public String cameraCatalog() { return cam.catalog(); }

        /** spec = "uvc" (capturadora) o "idLógico|idFísico|zoom" (lente del teléfono). */
        @JavascriptInterface public synchronized String nativeStart(String spec, int w, int h, int fps) {
            if (!has(Manifest.permission.CAMERA)) {
                runOnUiThread(MainActivity.this::askRuntimePermissions);
                return "Android necesita el permiso de cámara";
            }
            boolean isUvc = "uvc".equals(spec);
            if (activeNative != null && !activeNative.equals(spec)) {
                if ("uvc".equals(activeNative)) uvc.stop(); else cam.stop();
            }
            String r = isUvc ? uvc.start(w, h, fps) : cam.start(spec, w, h, fps);
            activeNative = r.isEmpty() ? spec : null;
            return r;
        }

        @JavascriptInterface public synchronized void nativeStop() {
            uvc.stop();
            cam.stop();
            hub.end();
            activeNative = null;
        }

        @JavascriptInterface public String uvcSettings() { return uvc.settingsJson(); }

        // ---- salida RTMP: la página codifica el video (H.264) y entrega el audio en PCM

        @JavascriptInterface public String rtmpStart(String url, String key) {
            try {
                rtmp.start(url, key);
                aac.start(128);
                return "";
            } catch (IllegalArgumentException e) {
                return e.getMessage();
            } catch (Exception e) {
                return "No se pudo iniciar RTMP";
            }
        }

        @JavascriptInterface public void rtmpStop() {
            aac.stop();
            rtmp.stop();
        }

        @JavascriptInterface public String rtmpStatus() { return rtmp.statusJson(); }

        @JavascriptInterface public void rtmpVideoParams(int w, int h, double fps, int kbps) { rtmp.setVideoParams(w, h, fps, kbps); }

        @JavascriptInterface public void rtmpAudioParams(int kbps) { aac.start(kbps); }

        @JavascriptInterface public void rtmpVideoConfig(String b64) {
            try { rtmp.videoConfig(android.util.Base64.decode(b64, android.util.Base64.NO_WRAP)); } catch (Exception ignored) { }
        }

        @JavascriptInterface public void rtmpVideo(String b64, double tsMs, boolean key) {
            try { rtmp.video(android.util.Base64.decode(b64, android.util.Base64.NO_WRAP), (long) tsMs, key); } catch (Exception ignored) { }
        }

        @JavascriptInterface public void rtmpAudio(String b64, double tsMs, int sampleRate, int channels) {
            try { aac.feed(android.util.Base64.decode(b64, android.util.Base64.NO_WRAP), (long) (tsMs * 1000), sampleRate, channels); } catch (Exception ignored) { }
        }

        @JavascriptInterface public void copy(String text) {
            runOnUiThread(() -> {
                ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Señal", text));
            });
        }

        @JavascriptInterface public void share(String text) {
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType("text/plain");
                i.putExtra(Intent.EXTRA_TEXT, text);
                try { startActivity(Intent.createChooser(i, "Compartir enlace")); } catch (Exception ignored) { }
            });
        }
    }

    private static String jsonStr(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        return b.append('"').toString();
    }
}
