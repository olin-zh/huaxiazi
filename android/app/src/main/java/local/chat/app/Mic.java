package local.chat.app;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.ParcelFileDescriptor;

import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;

/**
 * 自己录音，通过管道交给系统的本机识别。
 * 不让识别服务自己开麦克风：实测它会收不到声音，刚开始就取消时还会一直占着麦克风不放。
 * 录音跨着好几轮识别一直开着，两轮之间的声音先存着，下一轮接着送，不会丢字。
 */
final class Mic {
    interface Level { void on(float v); }

    static final int RATE = 16000;
    private static final int CHUNK = RATE / 1000 * 2 * 40; // 40 毫秒
    private static final int KEEP = 250;                   // 没人取时最多存 10 秒

    private final Level level;
    private final LinkedBlockingDeque<byte[]> q = new LinkedBlockingDeque<>();
    private volatile boolean on;
    private Thread thread;
    private Feed feed;
    private final java.io.ByteArrayOutputStream heard = new java.io.ByteArrayOutputStream(); // 已经送去识别的声音，留一份给自带的识别听写

    Mic(Level level) { this.level = level; }

    /** 开麦克风；开不了返回 false */
    @android.annotation.SuppressLint("MissingPermission") // 调用前 MainActivity 已经要过权限
    boolean start() {
        int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        AudioRecord r;
        try {
            r = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(min, CHUNK * 8));
        } catch (Exception e) { return false; }
        if (r.getState() != AudioRecord.STATE_INITIALIZED) { r.release(); return false; }
        try { r.startRecording(); } catch (IllegalStateException e) { r.release(); return false; }
        if (r.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) { r.release(); return false; }
        on = true;
        thread = new Thread(() -> run(r), "mic");
        thread.start();
        return true;
    }

    private void run(AudioRecord r) {
        try {
            while (on) {
                byte[] b = new byte[CHUNK];
                int n = r.read(b, 0, CHUNK);
                if (n <= 0) break;
                if (n < CHUNK) b = java.util.Arrays.copyOf(b, n);
                while (q.size() >= KEEP) q.pollFirst();
                q.addLast(b);
                level.on(db(b));
            }
        } finally {
            on = false;
            try { r.stop(); } catch (IllegalStateException ignored) {}
            r.release();
        }
    }

    /** 这一小段的音量（分贝，最响是 0） */
    private static float db(byte[] b) {
        double s = 0; int n = b.length / 2;
        for (int i = 0; i < n; i++) { int v = (short) ((b[2 * i] & 0xff) | (b[2 * i + 1] << 8)); s += (double) v * v; }
        return (float) (10 * Math.log10(s / Math.max(1, n) / (32768.0 * 32768.0) + 1e-10));
    }

    /** 新一轮识别：返回给识别服务读的那一头，读的一头由 opened() 或下一轮关掉 */
    ParcelFileDescriptor next() throws IOException {
        endFeed();
        ParcelFileDescriptor[] p = ParcelFileDescriptor.createPipe();
        feed = new Feed(p[0], p[1]);
        feed.start();
        return p[0];
    }

    /** 识别服务已经拿到它那一头：我们手里的这份可以关了 */
    void opened() { if (feed != null) feed.closeRead(); }

    /** 这一轮的声音到此为止；录音不停，后面的留给下一轮 */
    void cut() { endFeed(); }

    /** 取走上次取之后送出去的声音 */
    byte[] take() { synchronized (heard) { byte[] b = heard.toByteArray(); heard.reset(); return b; } }

    /** 这一轮没人说话：只留最后几秒，免得越攒越长 */
    void trim(int seconds) {
        synchronized (heard) {
            int max = RATE * 2 * seconds;
            if (heard.size() <= max) return;
            byte[] b = heard.toByteArray(); heard.reset(); heard.write(b, b.length - max, max);
        }
    }

    /** 停止录音，把已经录到的送完后收尾 */
    void stop() { on = false; }

    /** 马上放弃 */
    void close() { on = false; endFeed(); q.clear(); }

    private void endFeed() { if (feed != null) { feed.end(); feed = null; } }

    private final class Feed extends Thread {
        private final ParcelFileDescriptor r;
        private final OutputStream w;
        private volatile boolean open = true;

        Feed(ParcelFileDescriptor r, ParcelFileDescriptor w) {
            super("mic-feed");
            this.r = r;
            this.w = new ParcelFileDescriptor.AutoCloseOutputStream(w);
        }

        @Override public void run() {
            byte[] b = null;
            try {
                while (open) {
                    b = q.pollFirst(60, TimeUnit.MILLISECONDS);
                    if (b == null) { if (!on && (thread == null || !thread.isAlive()) && q.isEmpty()) break; continue; }
                    if (!open) break;
                    w.write(b);
                    synchronized (heard) { heard.write(b, 0, b.length); }
                    b = null;
                }
            } catch (IOException | InterruptedException ignored) {}
            if (b != null) q.addFirst(b); // 没送出去：留给下一轮
            try { w.close(); } catch (IOException ignored) {}
        }

        synchronized void closeRead() { try { r.close(); } catch (IOException ignored) {} }

        void end() { open = false; closeRead(); try { w.close(); } catch (IOException ignored) {} }
    }
}
