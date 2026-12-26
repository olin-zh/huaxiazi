package local.chat.app;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;

/** 下载一个大文件：断了能接着下，下完核对大小和校验值 */
final class Fetch {
    private Thread last;
    private volatile int round;

    interface Job { void run(BooleanSupplier go); }
    /** 开始一次下载。暂停后马上又点继续时，等上一次真的停了再动，免得两个线程同时写一个文件 */
    synchronized void start(String name, Job job) {
        int my = ++round;
        Thread old = last;
        last = new Thread(() -> {
            try { if (old != null) old.join(); } catch (InterruptedException e) { return; }
            job.run(() -> my == round);
        }, name);
        last.start();
    }
    synchronized void stop() { round++; }

    /** 下到 part，核对好再改名成 to。go 变成 false 就停下（留着 part，下次接着下）；got 报已经下了多少。内容不对抛 IllegalStateException */
    static void get(String url, File part, File to, long bytes, String sha, BooleanSupplier go, LongConsumer got) throws IOException {
        if (part.length() > bytes) part.delete();
        long at = part.length();
        got.accept(at);
        if (at < bytes) {
            HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
            h.setConnectTimeout(15000); h.setReadTimeout(30000);
            if (at > 0) h.setRequestProperty("Range", "bytes=" + at + "-");
            try {
                int code = h.getResponseCode();
                if (code != 200 && code != 206) throw new IOException("HTTP " + code);
                if (code == 200) at = 0;
                try (InputStream in = h.getInputStream(); OutputStream o = new FileOutputStream(part, code == 206)) {
                    byte[] b = new byte[1 << 16];
                    for (int n; go.getAsBoolean() && (n = in.read(b)) > 0; ) { o.write(b, 0, n); at += n; got.accept(at); if (at > bytes) throw new IOException("too long"); }
                }
            } finally { h.disconnect(); }
            if (!go.getAsBoolean()) return;
            if (at != bytes) throw new IOException(at + " / " + bytes);
        }
        if (!sha.equals(sha(part))) { part.delete(); throw new IllegalStateException("下载的文件不对，已删掉，再试一次"); }
        if (!part.renameTo(to)) throw new IllegalStateException("存不进去");
    }

    private static String sha(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            byte[] b = new byte[1 << 16];
            for (int n; (n = in.read(b)) > 0; ) d.update(b, 0, n);
            StringBuilder s = new StringBuilder();
            for (byte x : d.digest()) s.append(String.format("%02x", x));
            return s.toString();
        } catch (java.security.NoSuchAlgorithmException e) { throw new IOException(e); }
    }
}
