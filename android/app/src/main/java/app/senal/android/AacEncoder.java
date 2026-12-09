package app.senal.android;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.util.Log;

import java.nio.ByteBuffer;

/**
 * Audio para RTMP: recibe PCM de 16 bits (del mismo micrófono o capturadora elegido en la app)
 * y lo codifica en AAC-LC con el codificador del teléfono. Si deja de llegar audio (micrófono
 * ausente o pausado), rellena con silencio: YouTube y otros cortan la transmisión sin pista de audio.
 */
final class AacEncoder {
    private static final String TAG = "SenalAac";

    private final RtmpPublisher pub;
    private MediaCodec codec;
    private int sr, ch, kbps = 128;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    private long startWall, lastFeedWall, endPtsUs = -1;
    private Thread filler;
    private volatile boolean running;

    AacEncoder(RtmpPublisher p) { pub = p; }

    synchronized void start(int bitrateKbps) {
        stop();
        kbps = Math.max(64, bitrateKbps);
        running = true;
        startWall = System.currentTimeMillis();
        lastFeedWall = 0;
        endPtsUs = -1;
        filler = new Thread(this::fillLoop, "SenalAacFill");
        filler.setDaemon(true);
        filler.start();
    }

    synchronized void stop() {
        running = false;
        if (filler != null) filler.interrupt();
        filler = null;
        release();
    }

    /** pcm: entrelazado, 16 bits little-endian. */
    synchronized void feed(byte[] pcm, long ptsUs, int sampleRate, int channels) {
        if (!running) return;
        lastFeedWall = System.currentTimeMillis();
        encode(pcm, ptsUs, sampleRate, channels);
    }

    private void fillLoop() {
        while (running) {
            try { Thread.sleep(100); } catch (InterruptedException e) { return; }
            synchronized (this) {
                if (!running) return;
                long now = System.currentTimeMillis();
                boolean silent = lastFeedWall == 0 ? now - startWall > 600 : now - lastFeedWall > 400;
                if (!silent) continue;
                int rate = sr > 0 ? sr : 48000, chans = ch > 0 ? ch : 2;
                long nowUs = (now - startWall) * 1000;
                long from = endPtsUs < 0 ? nowUs - 100_000 : endPtsUs;
                if (nowUs - from > 1_000_000) from = nowUs - 100_000;   // no inventar segundos de golpe
                int frames = (int) ((nowUs - from) * rate / 1_000_000);
                if (frames <= 0) continue;
                encode(new byte[frames * chans * 2], from, rate, chans);
            }
        }
    }

    private void encode(byte[] pcm, long ptsUs, int sampleRate, int channels) {
        try {
            channels = Math.max(1, Math.min(2, channels));
            if (codec == null || sampleRate != sr || channels != ch) configure(sampleRate, channels);
            if (codec == null) return;
            int frameBytes = 2 * ch;
            int off = 0;
            while (off < pcm.length) {
                int idx = codec.dequeueInputBuffer(20_000);
                if (idx < 0) { drain(); continue; }
                ByteBuffer b = codec.getInputBuffer(idx);
                if (b == null) break;
                b.clear();
                int n = Math.min(b.remaining() / frameBytes * frameBytes, pcm.length - off);
                b.put(pcm, off, n);
                long pts = ptsUs + (long) (off / frameBytes) * 1_000_000L / sr;
                codec.queueInputBuffer(idx, 0, n, pts, 0);
                off += n;
                drain();
            }
            long end = ptsUs + (long) (pcm.length / frameBytes) * 1_000_000L / sr;
            if (end > endPtsUs) endPtsUs = end;
            drain();
        } catch (Exception e) {
            Log.w(TAG, "encode", e);
            release();
        }
    }

    private void configure(int sampleRate, int channels) throws Exception {
        release();
        sr = sampleRate;
        ch = channels;
        MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sr, ch);
        f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        f.setInteger(MediaFormat.KEY_BIT_RATE, kbps * 1000);
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 32 * 1024);
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        codec.start();
        pub.setAudioParams(sr, ch, kbps);
    }

    private void drain() {
        while (true) {
            int idx = codec.dequeueOutputBuffer(info, 0);
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                ByteBuffer csd = codec.getOutputFormat().getByteBuffer("csd-0");
                if (csd != null) pub.audioConfig(bytes(csd, 0, csd.remaining()));
                continue;
            }
            if (idx < 0) return;
            ByteBuffer b = codec.getOutputBuffer(idx);
            if (b != null && info.size > 0) {
                byte[] d = bytes(b, info.offset, info.size);
                if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) pub.audioConfig(d);
                else pub.audio(d, info.presentationTimeUs / 1000);
            }
            codec.releaseOutputBuffer(idx, false);
        }
    }

    private static byte[] bytes(ByteBuffer b, int off, int len) {
        byte[] d = new byte[len];
        ByteBuffer dup = b.duplicate();
        dup.position(off);
        dup.limit(off + len);
        dup.get(d);
        return d;
    }

    private void release() {
        if (codec != null) {
            try { codec.stop(); } catch (Exception ignored) { }
            try { codec.release(); } catch (Exception ignored) { }
        }
        codec = null;
        sr = 0;
        ch = 0;
    }
}
