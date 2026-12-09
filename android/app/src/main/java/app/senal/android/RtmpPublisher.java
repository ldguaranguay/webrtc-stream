package app.senal.android;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Envío a un servidor RTMP / RTMPS (YouTube, Facebook, MediaMTX, nginx-rtmp, OBS…).
 * Recibe H.264 ya codificado (formato AVCC, con su AVCDecoderConfigurationRecord) y AAC
 * (con su AudioSpecificConfig) y lo publica como FLV. Se reconecta solo si se cae la red.
 * Java puro: no depende de Android, así se puede probar en cualquier JVM.
 */
public final class RtmpPublisher {
    /** Destino ya separado en servidor / aplicación / clave. */
    public static final class Target {
        public final boolean tls;
        public final String host, app, stream, tcUrl;
        public final int port;

        Target(boolean tls, String host, int port, String hostPort, String app, String stream) {
            this.tls = tls; this.host = host; this.port = port; this.app = app; this.stream = stream;
            this.tcUrl = (tls ? "rtmps://" : "rtmp://") + hostPort + "/" + app;
        }
    }

    /** rtmp[s]://host[:puerto]/app[/más] + clave. Si la clave va vacía, el último tramo de la URL es la clave. */
    public static Target parse(String url, String key) {
        if (url == null) throw new IllegalArgumentException("Escribe la URL del servidor RTMP");
        url = url.trim();
        key = key == null ? "" : key.trim();
        String low = url.toLowerCase();
        boolean tls;
        if (low.startsWith("rtmps://")) tls = true;
        else if (low.startsWith("rtmp://")) tls = false;
        else throw new IllegalArgumentException("La URL debe empezar con rtmp:// o rtmps://");
        String rest = url.substring(tls ? 8 : 7);
        int slash = rest.indexOf('/');
        String hostPort = slash < 0 ? rest : rest.substring(0, slash);
        String path = slash < 0 ? "" : rest.substring(slash + 1);
        while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        String host = hostPort;
        int port = tls ? 443 : 1935;
        int colon = hostPort.lastIndexOf(':');
        if (colon > 0 && hostPort.indexOf(']') < colon) {
            host = hostPort.substring(0, colon);
            try { port = Integer.parseInt(hostPort.substring(colon + 1)); }
            catch (NumberFormatException e) { throw new IllegalArgumentException("El puerto de la URL no es válido"); }
        }
        if (host.startsWith("[") && host.endsWith("]")) host = host.substring(1, host.length() - 1);
        if (host.isEmpty()) throw new IllegalArgumentException("Falta el servidor en la URL");
        String app, stream;
        if (!key.isEmpty()) { app = path; stream = key; }
        else {
            int i = path.lastIndexOf('/');
            if (i < 0) { app = ""; stream = path; }      // como OBS con servidor rtmp://host y clave = ruta
            else { app = path.substring(0, i); stream = path.substring(i + 1); }
        }
        if (stream.isEmpty()) throw new IllegalArgumentException("Falta la clave de transmisión");
        return new Target(tls, host, port, hostPort, app, stream);
    }

    // ------------------------------------------------------------------ estado público

    private static final int K_VIDEO = 1, K_AUDIO = 2, K_VCFG = 3, K_ACFG = 4;

    private static final class Item {
        final int kind; final byte[] data; final long ts; final boolean key;
        Item(int kind, byte[] data, long ts, boolean key) { this.kind = kind; this.data = data; this.ts = ts; this.key = key; }
    }

    private final LinkedBlockingDeque<Item> queue = new LinkedBlockingDeque<>();
    private volatile long queuedBytes;
    private final Object qLock = new Object();

    private volatile boolean running;
    private volatile String state = "idle";     // idle, connecting, live, reconnecting, error
    private volatile String message = "";
    private volatile boolean needKey;
    private volatile long bytesOut, framesDropped;
    private long lastStatusBytes, lastStatusAt;
    private double kbps;
    private Thread worker;
    private volatile Socket socket;
    private Target target;

    // configuración de los flujos
    private volatile int width, height, videoKbps = 4000, audioKbps = 128, sampleRate = 48000, channels = 2;
    private volatile double fps = 30;
    private byte[] avcConfig, aacConfig;          // solo el hilo de envío

    public synchronized void start(String url, String key) {
        Target t = parse(url, key);
        stop();
        target = t;
        running = true;
        state = "connecting";
        message = "Conectando con " + t.host;
        clearQueue();
        worker = new Thread(this::run, "SenalRtmp");
        worker.start();
    }

    public synchronized void stop() {
        running = false;
        Thread w = worker;
        worker = null;
        closeSocket();
        if (w != null) {
            w.interrupt();
            try { w.join(1500); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
        }
        clearQueue();
        avcConfig = null;
        aacConfig = null;
        state = "idle";
        message = "";
    }

    public boolean isRunning() { return running; }

    /** La página debe enviar un cuadro clave cuanto antes (tras reconectar o descartar cuadros). */
    public boolean takeNeedKey() { boolean k = needKey; needKey = false; return k; }

    public void setVideoParams(int w, int h, double f, int kbps) { width = w; height = h; fps = f; if (kbps > 0) videoKbps = kbps; }

    public void setAudioParams(int sr, int ch, int kbps) { sampleRate = sr; channels = ch; if (kbps > 0) audioKbps = kbps; }

    public void videoConfig(byte[] avcC) { if (running && avcC != null && avcC.length > 4) offer(new Item(K_VCFG, avcC, 0, true)); }

    public void audioConfig(byte[] asc) { if (running && asc != null && asc.length >= 2) offer(new Item(K_ACFG, asc, 0, true)); }

    public void video(byte[] avcc, long tsMs, boolean key) {
        if (!running) return;
        long limit = Math.max(600_000L, (long) videoKbps * 1000 / 8 * 3);      // ~3 s de video en cola
        if (!key && queuedBytes > limit) { framesDropped++; needKey = true; return; }
        offer(new Item(K_VIDEO, avcc, tsMs, key));
    }

    public void audio(byte[] aac, long tsMs) {
        if (!running) return;
        long limit = Math.max(1_200_000L, (long) videoKbps * 1000 / 8 * 6);
        if (queuedBytes > limit) return;
        offer(new Item(K_AUDIO, aac, tsMs, false));
    }

    /** {"state":..., "message":..., "kbps":..., "queueMs":..., "dropped":...} */
    public synchronized String statusJson() {
        long now = System.currentTimeMillis();
        long b = bytesOut;
        if (lastStatusAt > 0 && now - lastStatusAt >= 500) {
            kbps = (b - lastStatusBytes) * 8.0 / (now - lastStatusAt);
            lastStatusBytes = b; lastStatusAt = now;
        } else if (lastStatusAt == 0) { lastStatusAt = now; lastStatusBytes = b; }
        long rate = Math.max(1, (videoKbps + audioKbps) * 1000L / 8);
        long queueMs = queuedBytes * 1000 / rate;
        return "{\"state\":\"" + state + "\",\"message\":" + json(message) + ",\"kbps\":" + Math.round(kbps)
                + ",\"queueMs\":" + queueMs + ",\"dropped\":" + framesDropped
                + ",\"needKey\":" + takeNeedKey()
                + ",\"target\":" + json(target == null ? "" : target.host) + "}";
    }

    private void offer(Item it) {
        synchronized (qLock) { queuedBytes += it.data.length; }
        queue.offer(it);
    }

    private Item take(long ms) throws InterruptedException {
        Item it = queue.poll(ms, TimeUnit.MILLISECONDS);
        if (it != null) synchronized (qLock) { queuedBytes -= it.data.length; }
        return it;
    }

    private void clearQueue() {
        synchronized (qLock) { queue.clear(); queuedBytes = 0; }
    }

    // ------------------------------------------------------------------ hilo de envío

    private void run() {
        int attempt = 0;
        while (running) {
            try {
                session();
                attempt = 0;
            } catch (InterruptedException e) {
                break;
            } catch (Exception e) {
                if (!running) break;
                attempt++;
                state = "reconnecting";
                message = friendly(e);
            } finally {
                closeSocket();
            }
            if (!running) break;
            // Conservamos las configuraciones de códec; descartamos los cuadros viejos.
            List<Item> keep = new ArrayList<>();
            synchronized (qLock) {
                for (Item it : queue) if (it.kind == K_VCFG || it.kind == K_ACFG) keep.add(it);
                queue.clear(); queuedBytes = 0;
            }
            for (Item it : keep) offer(it);
            long wait = Math.min(10_000L, 1000L << Math.min(attempt, 4));
            try { Thread.sleep(attempt <= 1 ? 1000 : wait); } catch (InterruptedException e) { break; }
            if (running) message = "Reintentando: " + message;
        }
        if (!running) { state = "idle"; }
    }

    // estado de una conexión
    private OutputStream out;
    private int outChunk = 128, inChunk = 128;
    private final Object rpcLock = new Object();
    private boolean connected;
    private double streamId = -1;
    private String publishCode, fatal;
    private long windowAck = 2_500_000, received, lastAck;

    private void session() throws Exception {
        Target t = target;
        if (!"reconnecting".equals(state)) state = "connecting";
        synchronized (rpcLock) { connected = false; streamId = -1; publishCode = null; fatal = null; }
        outChunk = 128; inChunk = 128; received = 0; lastAck = 0;

        Socket s;
        if (t.tls) {
            Socket raw = new Socket();
            raw.connect(new InetSocketAddress(t.host, t.port), 10_000);
            SSLSocket ssl = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(raw, t.host, t.port, true);
            ssl.startHandshake();
            s = ssl;
        } else {
            s = new Socket();
            s.connect(new InetSocketAddress(t.host, t.port), 10_000);
        }
        socket = s;
        s.setTcpNoDelay(true);
        s.setSoTimeout(15_000);
        try { s.setSendBufferSize(512 * 1024); } catch (Exception ignored) { }
        out = new BufferedOutputStream(s.getOutputStream(), 64 * 1024);
        DataInputStream in = new DataInputStream(new BufferedInputStream(s.getInputStream(), 16 * 1024));

        handshake(in);

        Thread reader = new Thread(() -> readLoop(in), "SenalRtmpIn");
        reader.setDaemon(true);
        reader.start();

        // Cuadros grandes: menos cabeceras.
        writeMessage(2, 1, 0, 0, u32(4096));
        outChunk = 4096;

        Map<String, Object> cmd = new LinkedHashMap<>();
        cmd.put("app", t.app);
        cmd.put("type", "nonprivate");
        cmd.put("flashVer", "FMLE/3.0 (compatible; Senal)");
        cmd.put("tcUrl", t.tcUrl);
        command(3, 0, "connect", 1, cmd);
        awaitRpc(() -> connected, 10_000, "El servidor no respondió a la conexión");

        command(3, 0, "releaseStream", 2, null, t.stream);
        command(3, 0, "FCPublish", 3, null, t.stream);
        command(3, 0, "createStream", 4, null);
        awaitRpc(() -> streamId >= 0, 10_000, "El servidor no abrió el canal de transmisión");

        int sid = (int) streamId;
        command(4, sid, "publish", 5, null, t.stream, "live");
        try {
            awaitRpc(() -> publishCode != null, 6_000, null);
        } catch (IOException e) {
            if (fatal != null) throw e;
        }
        synchronized (rpcLock) {
            if (publishCode != null && !publishCode.contains("Start")) throw new IOException(publishMsg(publishCode));
        }

        // ---- en vivo: los cuadros acumulados mientras conectaba ya son viejos
        List<Item> cfg = new ArrayList<>();
        synchronized (qLock) {
            for (Item it : queue) if (it.kind == K_VCFG || it.kind == K_ACFG) cfg.add(it);
            queue.clear(); queuedBytes = 0;
        }
        for (Item it : cfg) { if (it.kind == K_VCFG) avcConfig = it.data; else aacConfig = it.data; }
        s.setSoTimeout(0);
        state = "live";
        message = "Enviando a " + t.host;
        sendMetadata(sid);
        if (avcConfig != null) sendVideoTag(sid, avcConfig, 0, true, true);
        if (aacConfig != null) sendAudioTag(sid, aacConfig, 0, true);
        boolean waitKey = true;
        needKey = true;
        long base = -1, lastV = 0, lastA = 0;
        long lastFlushCheck = System.currentTimeMillis();

        while (running) {
            if (fatal != null) throw new IOException(fatal);
            if (!reader.isAlive()) throw new EOFException("El servidor cerró la conexión");
            Item it = take(500);
            if (it == null) continue;
            switch (it.kind) {
                case K_VCFG:
                    if (avcConfig == null || !java.util.Arrays.equals(avcConfig, it.data)) {
                        avcConfig = it.data;
                        sendVideoTag(sid, avcConfig, base < 0 ? 0 : lastV, true, true);
                        waitKey = true;
                    }
                    break;
                case K_ACFG:
                    if (aacConfig == null || !java.util.Arrays.equals(aacConfig, it.data)) {
                        aacConfig = it.data;
                        sendAudioTag(sid, aacConfig, base < 0 ? 0 : lastA, true);
                    }
                    break;
                case K_VIDEO:
                    if (avcConfig == null) break;
                    if (waitKey && !it.key) { needKey = true; break; }
                    if (base < 0) base = it.ts;
                    waitKey = false;
                    long tv = Math.max(lastV, Math.max(0, it.ts - base));
                    lastV = tv;
                    sendVideoTag(sid, it.data, tv, it.key, false);
                    break;
                case K_AUDIO:
                    if (aacConfig == null || base < 0) break;
                    long ta = Math.max(lastA, Math.max(0, it.ts - base));
                    lastA = ta;
                    sendAudioTag(sid, it.data, ta, false);
                    break;
                default:
                    break;
            }
            long now = System.currentTimeMillis();
            if (now - lastFlushCheck > 2000) { lastFlushCheck = now; message = "Enviando a " + t.host; }
        }
        // cierre ordenado
        try {
            command(3, 0, "FCUnpublish", 6, null, t.stream);
            command(3, 0, "deleteStream", 7, null, (double) sid);
        } catch (IOException ignored) { }
    }

    private interface Cond { boolean ok(); }

    private void awaitRpc(Cond c, long ms, String timeoutMsg) throws IOException, InterruptedException {
        long end = System.currentTimeMillis() + ms;
        synchronized (rpcLock) {
            while (!c.ok()) {
                if (fatal != null) throw new IOException(fatal);
                if (!running) throw new InterruptedException();
                long left = end - System.currentTimeMillis();
                if (left <= 0) throw new IOException(timeoutMsg == null ? "Sin respuesta del servidor" : timeoutMsg);
                rpcLock.wait(Math.min(left, 250));
            }
        }
    }

    private void handshake(DataInputStream in) throws IOException {
        byte[] c1 = new byte[1536];
        new Random().nextBytes(c1);
        int t = (int) (System.currentTimeMillis() / 1000);
        c1[0] = (byte) (t >>> 24); c1[1] = (byte) (t >>> 16); c1[2] = (byte) (t >>> 8); c1[3] = (byte) t;
        c1[4] = c1[5] = c1[6] = c1[7] = 0;
        out.write(3);
        out.write(c1);
        out.flush();
        int s0 = in.read();
        if (s0 < 0) throw new EOFException("El servidor cerró la conexión");
        if (s0 != 3) throw new IOException("Ese servidor no habla RTMP" + (target.tls ? "" : " (¿necesita rtmps://?)"));
        byte[] s1 = new byte[1536];
        in.readFully(s1);
        out.write(s1);       // C2 = eco de S1
        out.flush();
        byte[] s2 = new byte[1536];
        in.readFully(s2);
    }

    // ------------------------------------------------------------------ lectura

    private static final class InState { long ts, delta; int len, type, msid; byte[] buf; int got; boolean ext; }

    private void readLoop(DataInputStream in) {
        Map<Integer, InState> st = new HashMap<>();
        try {
            while (running) {
                int b0 = in.readUnsignedByte();
                count(1);
                int fmt = b0 >>> 6, csid = b0 & 0x3f;
                if (csid == 0) { csid = 64 + in.readUnsignedByte(); count(1); }
                else if (csid == 1) { csid = 64 + in.readUnsignedByte() + in.readUnsignedByte() * 256; count(2); }
                InState s = st.get(csid);
                if (s == null) { s = new InState(); st.put(csid, s); }
                if (fmt <= 2) {
                    long ts = u24(in); count(3);
                    if (fmt <= 1) { s.len = (int) u24(in); s.type = in.readUnsignedByte(); count(4); }
                    if (fmt == 0) { s.msid = Integer.reverseBytes(in.readInt()); count(4); }
                    s.ext = ts == 0xFFFFFF;
                    if (s.ext) { ts = in.readInt() & 0xFFFFFFFFL; count(4); }
                    if (fmt == 0) s.ts = ts; else { s.delta = ts; }
                    if (s.buf == null || s.got == 0) { if (fmt != 0) s.ts += s.delta; }
                } else {
                    if (s.ext) { in.readInt(); count(4); }
                    if (s.buf == null || s.got == 0) s.ts += s.delta;
                }
                if (s.buf == null || s.got == 0) { s.buf = new byte[s.len]; s.got = 0; }
                int n = Math.min(inChunk, s.len - s.got);
                in.readFully(s.buf, s.got, n);
                count(n);
                s.got += n;
                if (s.got >= s.len) {
                    byte[] msg = s.buf;
                    s.buf = null; s.got = 0;
                    onMessage(s.type, msg);
                }
            }
        } catch (Exception e) {
            if (running) {
                synchronized (rpcLock) {
                    if (fatal == null) fatal = state.equals("live") ? "Se cortó la conexión con el servidor" : "El servidor cerró la conexión";
                    rpcLock.notifyAll();
                }
            }
        }
    }

    private void count(int n) throws IOException {
        received += n;
        if (received - lastAck >= windowAck / 2) {
            lastAck = received;
            writeMessage(2, 3, 0, 0, u32((int) received));
        }
    }

    private void onMessage(int type, byte[] m) throws IOException {
        switch (type) {
            case 1: inChunk = ((m[0] & 0x7f) << 24) | ((m[1] & 0xff) << 16) | ((m[2] & 0xff) << 8) | (m[3] & 0xff); break;
            case 5: windowAck = ((m[0] & 0xffL) << 24) | ((m[1] & 0xff) << 16) | ((m[2] & 0xff) << 8) | (m[3] & 0xff); break;
            case 6: writeMessage(2, 5, 0, 0, u32((int) windowAck)); break;
            case 4:
                if (m.length >= 6 && m[0] == 0 && m[1] == 6) {      // ping → pong
                    byte[] r = new byte[6];
                    r[1] = 7;
                    System.arraycopy(m, 2, r, 2, 4);
                    writeMessage(2, 4, 0, 0, r);
                }
                break;
            case 20: onCommand(Amf.decodeAll(m)); break;
            default: break;
        }
    }

    private void onCommand(List<Object> v) {
        if (v.isEmpty() || !(v.get(0) instanceof String)) return;
        String name = (String) v.get(0);
        double txn = v.size() > 1 && v.get(1) instanceof Double ? (Double) v.get(1) : 0;
        synchronized (rpcLock) {
            if ("_result".equals(name)) {
                if (txn == 1) connected = true;
                else if (txn == 4) {
                    for (int i = 2; i < v.size(); i++) if (v.get(i) instanceof Double) { streamId = (Double) v.get(i); break; }
                    if (streamId < 0) streamId = 1;
                }
            } else if ("_error".equals(name)) {
                String d = describe(v);
                if (txn == 1 || txn == 4 || txn == 5) fatal = d.isEmpty() ? "El servidor rechazó la conexión" : "El servidor rechazó la conexión: " + d;
            } else if ("onStatus".equals(name)) {
                String code = "";
                String desc = describe(v);
                for (Object o : v) if (o instanceof Map) { Object c = ((Map<?, ?>) o).get("code"); if (c != null) code = c.toString(); }
                if (code.startsWith("NetStream.Publish.")) {
                    publishCode = code;
                    if (!code.contains("Start")) fatal = publishMsg(code) + (desc.isEmpty() ? "" : " (" + desc + ")");
                } else if (code.contains("Failed") || code.contains("Rejected") || code.contains("Error")) {
                    fatal = "El servidor rechazó la transmisión: " + (desc.isEmpty() ? code : desc);
                }
            } else if ("close".equals(name)) {
                fatal = "El servidor cerró la transmisión";
            }
            rpcLock.notifyAll();
        }
    }

    private static String describe(List<Object> v) {
        for (Object o : v) if (o instanceof Map) {
            Object d = ((Map<?, ?>) o).get("description");
            if (d != null && !d.toString().isEmpty()) return d.toString();
            Object c = ((Map<?, ?>) o).get("code");
            if (c != null) return c.toString();
        }
        return "";
    }

    private static String publishMsg(String code) {
        if (code.contains("BadName")) return "La clave de transmisión no es válida o ya está en uso";
        if (code.contains("Unauthorized") || code.contains("Rejected")) return "El servidor no autorizó la transmisión (revisa la clave)";
        return "El servidor no aceptó la transmisión (" + code + ")";
    }

    // ------------------------------------------------------------------ escritura

    private void sendMetadata(int sid) throws IOException {
        Map<String, Object> md = new LinkedHashMap<>();
        if (width > 0) { md.put("width", (double) width); md.put("height", (double) height); }
        md.put("framerate", fps);
        md.put("videocodecid", 7.0);
        md.put("videodatarate", (double) videoKbps);
        md.put("audiocodecid", 10.0);
        md.put("audiodatarate", (double) audioKbps);
        md.put("audiosamplerate", (double) sampleRate);
        md.put("audiosamplesize", 16.0);
        md.put("audiochannels", (double) channels);
        md.put("stereo", channels > 1);
        md.put("encoder", "Senal Android");
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        Amf.string(b, "@setDataFrame");
        Amf.string(b, "onMetaData");
        Amf.ecma(b, md);
        writeMessage(5, 18, sid, 0, b.toByteArray());
    }

    private void sendVideoTag(int sid, byte[] data, long ts, boolean key, boolean config) throws IOException {
        byte[] p = new byte[5 + data.length];
        p[0] = (byte) ((key ? 0x10 : 0x20) | 7);
        p[1] = (byte) (config ? 0 : 1);
        System.arraycopy(data, 0, p, 5, data.length);
        writeMessage(6, 9, sid, ts, p);
    }

    private void sendAudioTag(int sid, byte[] data, long ts, boolean config) throws IOException {
        byte[] p = new byte[2 + data.length];
        p[0] = (byte) 0xAF;          // AAC, 44 kHz (fijo en FLV), 16 bits, estéreo
        p[1] = (byte) (config ? 0 : 1);
        System.arraycopy(data, 0, p, 2, data.length);
        writeMessage(4, 8, sid, ts, p);
    }

    private void command(int csid, int msid, String name, double txn, Map<String, Object> obj, Object... args) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        Amf.string(b, name);
        Amf.number(b, txn);
        if (obj == null) b.write(5); else Amf.object(b, obj);
        for (Object a : args) Amf.value(b, a);
        writeMessage(csid, 20, msid, 0, b.toByteArray());
    }

    private final Object writeLock = new Object();
    private final byte[] hdr = new byte[18];

    private void writeMessage(int csid, int type, int msid, long ts, byte[] p) throws IOException {
        synchronized (writeLock) {
            OutputStream o = out;
            if (o == null) throw new IOException("Sin conexión");
            boolean ext = ts >= 0xFFFFFF;
            int t3 = ext ? 0xFFFFFF : (int) ts;
            int h = 0;
            hdr[h++] = (byte) csid;
            hdr[h++] = (byte) (t3 >>> 16); hdr[h++] = (byte) (t3 >>> 8); hdr[h++] = (byte) t3;
            hdr[h++] = (byte) (p.length >>> 16); hdr[h++] = (byte) (p.length >>> 8); hdr[h++] = (byte) p.length;
            hdr[h++] = (byte) type;
            hdr[h++] = (byte) msid; hdr[h++] = (byte) (msid >>> 8); hdr[h++] = (byte) (msid >>> 16); hdr[h++] = (byte) (msid >>> 24);
            if (ext) { hdr[h++] = (byte) (ts >>> 24); hdr[h++] = (byte) (ts >>> 16); hdr[h++] = (byte) (ts >>> 8); hdr[h++] = (byte) ts; }
            o.write(hdr, 0, h);
            int off = 0;
            while (true) {
                int n = Math.min(outChunk, p.length - off);
                o.write(p, off, n);
                off += n;
                if (off >= p.length) break;
                o.write(0xC0 | csid);
                if (ext) { o.write((int) (ts >>> 24)); o.write((int) (ts >>> 16)); o.write((int) (ts >>> 8)); o.write((int) ts); }
            }
            o.flush();
            bytesOut += p.length + h;
        }
    }

    private void closeSocket() {
        Socket s = socket;
        socket = null;
        if (s != null) try { s.close(); } catch (IOException ignored) { }
        synchronized (writeLock) { out = null; }
    }

    // ------------------------------------------------------------------ utilidades

    private static long u24(InputStream in) throws IOException {
        int a = in.read(), b = in.read(), c = in.read();
        if ((a | b | c) < 0) throw new EOFException();
        return ((long) a << 16) | (b << 8) | c;
    }

    private static byte[] u32(int v) { return new byte[]{(byte) (v >>> 24), (byte) (v >>> 16), (byte) (v >>> 8), (byte) v}; }

    private static String friendly(Exception e) {
        String m = e.getMessage();
        if (e instanceof java.net.UnknownHostException) return "No se encuentra el servidor (revisa la URL o internet)";
        if (e instanceof java.net.ConnectException) return "El servidor no acepta conexiones en ese puerto";
        if (e instanceof java.net.SocketTimeoutException) return "El servidor no responde";
        if (e instanceof javax.net.ssl.SSLException) return "Falló la conexión segura (rtmps)";
        if (e instanceof EOFException && (m == null || m.isEmpty())) return "El servidor cerró la conexión";
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
    }

    static String json(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
            else b.append(c);
        }
        return b.append('"').toString();
    }

    /** AMF0, lo justo para RTMP. */
    static final class Amf {
        static void number(ByteArrayOutputStream b, double d) {
            b.write(0);
            long l = Double.doubleToLongBits(d);
            for (int i = 7; i >= 0; i--) b.write((int) (l >>> (i * 8)));
        }

        static void string(ByteArrayOutputStream b, String s) { b.write(2); raw(b, s); }

        static void raw(ByteArrayOutputStream b, String s) {
            byte[] u = s.getBytes(StandardCharsets.UTF_8);
            b.write(u.length >>> 8); b.write(u.length);
            b.write(u, 0, u.length);
        }

        static void value(ByteArrayOutputStream b, Object v) {
            if (v == null) b.write(5);
            else if (v instanceof String) string(b, (String) v);
            else if (v instanceof Boolean) { b.write(1); b.write((Boolean) v ? 1 : 0); }
            else if (v instanceof Number) number(b, ((Number) v).doubleValue());
            else if (v instanceof Map) {
                @SuppressWarnings("unchecked") Map<String, Object> m = (Map<String, Object>) v;
                object(b, m);
            } else string(b, v.toString());
        }

        static void object(ByteArrayOutputStream b, Map<String, Object> m) {
            b.write(3);
            props(b, m);
        }

        static void ecma(ByteArrayOutputStream b, Map<String, Object> m) {
            b.write(8);
            int n = m.size();
            b.write(n >>> 24); b.write(n >>> 16); b.write(n >>> 8); b.write(n);
            props(b, m);
        }

        private static void props(ByteArrayOutputStream b, Map<String, Object> m) {
            for (Map.Entry<String, Object> e : m.entrySet()) { raw(b, e.getKey()); value(b, e.getValue()); }
            b.write(0); b.write(0); b.write(9);
        }

        static List<Object> decodeAll(byte[] m) {
            List<Object> out = new ArrayList<>();
            int[] pos = {0};
            try { while (pos[0] < m.length) out.add(read(m, pos)); } catch (RuntimeException ignored) { }
            return out;
        }

        private static Object read(byte[] m, int[] p) {
            int t = m[p[0]++] & 0xff;
            switch (t) {
                case 0: {
                    long l = 0;
                    for (int i = 0; i < 8; i++) l = (l << 8) | (m[p[0]++] & 0xff);
                    return Double.longBitsToDouble(l);
                }
                case 1: return m[p[0]++] != 0;
                case 2: return str(m, p);
                case 3: return props(m, p);
                case 8: p[0] += 4; return props(m, p);
                case 5: case 6: return null;
                case 10: {
                    int n = ((m[p[0]] & 0xff) << 24) | ((m[p[0] + 1] & 0xff) << 16) | ((m[p[0] + 2] & 0xff) << 8) | (m[p[0] + 3] & 0xff);
                    p[0] += 4;
                    List<Object> l = new ArrayList<>();
                    for (int i = 0; i < n; i++) l.add(read(m, p));
                    return l;
                }
                case 12: {
                    int n = ((m[p[0]] & 0xff) << 24) | ((m[p[0] + 1] & 0xff) << 16) | ((m[p[0] + 2] & 0xff) << 8) | (m[p[0] + 3] & 0xff);
                    p[0] += 4;
                    String s = new String(m, p[0], n, StandardCharsets.UTF_8);
                    p[0] += n;
                    return s;
                }
                default: throw new RuntimeException("AMF " + t);
            }
        }

        private static String str(byte[] m, int[] p) {
            int n = ((m[p[0]] & 0xff) << 8) | (m[p[0] + 1] & 0xff);
            p[0] += 2;
            String s = new String(m, p[0], n, StandardCharsets.UTF_8);
            p[0] += n;
            return s;
        }

        private static Map<String, Object> props(byte[] m, int[] p) {
            Map<String, Object> o = new LinkedHashMap<>();
            while (p[0] + 3 <= m.length) {
                if (m[p[0]] == 0 && m[p[0] + 1] == 0 && m[p[0] + 2] == 9) { p[0] += 3; break; }
                String k = str(m, p);
                o.put(k, read(m, p));
            }
            return o;
        }
    }
}
