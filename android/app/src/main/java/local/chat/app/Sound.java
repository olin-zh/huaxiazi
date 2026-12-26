package local.chat.app;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** 把音频或视频文件里的声音读出来：混成单声道，采样率照原样。最多读前 5 分钟 */
final class Sound {
    private static final int LONGEST = 300;

    static final class Clip {
        short[] pcm = new short[1 << 18]; int n, hz; boolean cut;

        private void add(float v) {
            if (n == pcm.length) pcm = Arrays.copyOf(pcm, n * 2);
            pcm[n++] = (short) Math.max(-32768, Math.min(32767, Math.round(v * 32768)));
        }

        /** 给界面画波形用：{sec, cut, peaks:[0 到 100]} */
        String info() {
            StringBuilder b = new StringBuilder("{\"sec\":" + Math.round(n * 10.0 / hz) / 10.0 + ",\"cut\":" + cut + ",\"peaks\":[");
            int bars = 240, top = 1; int[] p = new int[bars];
            for (int i = 0; i < n; i++) { int k = (int) (i * (long) bars / n), v = Math.abs((int) pcm[i]); if (v > p[k]) p[k] = v; if (v > top) top = v; }
            for (int i = 0; i < bars; i++) b.append(i == 0 ? "" : ",").append(p[i] * 100 / top);
            return b.append("]}").toString();
        }
    }

    interface Stop { boolean yes(); }

    static Clip read(Context c, Uri uri, Stop stop) throws IOException {
        MediaExtractor ex = new MediaExtractor();
        MediaCodec dec = null;
        try {
            ex.setDataSource(c, uri, null);
            MediaFormat f = null;
            for (int i = 0; i < ex.getTrackCount() && f == null; i++) {
                MediaFormat t = ex.getTrackFormat(i);
                if (t.getString(MediaFormat.KEY_MIME).startsWith("audio/")) { f = t; ex.selectTrack(i); }
            }
            if (f == null) throw new IOException("没有声音");
            dec = MediaCodec.createDecoderByType(f.getString(MediaFormat.KEY_MIME));
            dec.configure(f, null, null, 0);
            dec.start();
            Clip out = new Clip();
            int hz = f.getInteger(MediaFormat.KEY_SAMPLE_RATE), ch = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT), enc = f.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT);
            MediaCodec.BufferInfo b = new MediaCodec.BufferInfo();
            boolean fed = false; int idle = 0;
            while (!stop.yes()) {
                if (!fed) {
                    int i = dec.dequeueInputBuffer(5000);
                    if (i >= 0) {
                        int k = ex.readSampleData(dec.getInputBuffer(i), 0);
                        if (k < 0) { dec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); fed = true; }
                        else { dec.queueInputBuffer(i, 0, k, ex.getSampleTime(), 0); ex.advance(); }
                    }
                }
                int o = dec.dequeueOutputBuffer(b, 5000);
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat g = dec.getOutputFormat();
                    hz = g.getInteger(MediaFormat.KEY_SAMPLE_RATE); ch = g.getInteger(MediaFormat.KEY_CHANNEL_COUNT); enc = g.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT);
                } else if (o >= 0) {
                    idle = 0;
                    ByteBuffer d = dec.getOutputBuffer(o);
                    d.position(b.offset).limit(b.offset + b.size);
                    mix(d.slice().order(ByteOrder.nativeOrder()), ch, enc, out);
                    dec.releaseOutputBuffer(o, false);
                    if (out.n >= (long) hz * LONGEST) { out.n = hz * LONGEST; out.cut = true; break; }
                    if ((b.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                } else if (fed && ++idle > 400) break; // 坏文件：送完了却一直没有结尾
            }
            out.hz = hz;
            if (out.n < hz / 2 || hz < 8000) throw new IOException("太短");
            return out;
        } finally {
            if (dec != null) dec.release();
            ex.release();
        }
    }

    private static void mix(ByteBuffer d, int ch, int enc, Clip out) throws IOException {
        int w = enc == AudioFormat.ENCODING_PCM_16BIT ? 2 : enc == AudioFormat.ENCODING_PCM_FLOAT || enc == AudioFormat.ENCODING_PCM_32BIT ? 4 : enc == AudioFormat.ENCODING_PCM_24BIT_PACKED ? 3 : enc == AudioFormat.ENCODING_PCM_8BIT ? 1 : 0;
        if (w == 0) throw new IOException("不认识的格式");
        while (d.remaining() >= w * ch) {
            float s = 0;
            for (int i = 0; i < ch; i++) switch (enc) {
                case AudioFormat.ENCODING_PCM_16BIT: s += d.getShort() / 32768f; break;
                case AudioFormat.ENCODING_PCM_FLOAT: s += d.getFloat(); break;
                case AudioFormat.ENCODING_PCM_32BIT: s += d.getInt() / 2147483648f; break;
                case AudioFormat.ENCODING_PCM_8BIT: s += ((d.get() & 0xff) - 128) / 128f; break;
                default: { int v = (d.get() & 0xff) | (d.get() & 0xff) << 8 | d.get() << 16; s += v / 8388608f; }
            }
            out.add(s / ch);
        }
    }
}
