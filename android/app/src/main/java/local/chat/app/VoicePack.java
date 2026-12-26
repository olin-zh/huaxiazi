package local.chat.app;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 语音包：NeuTTS 模型、日语词典、拼音数据和自带的声音。不在安装包里，用户在设置里下载，解开放在 files/voice。
 * 下载地址、校验值和文件清单在 assets/voice-pack.json（由 neutts/build.sh 生成）。
 * 0.13.4 以前语音文件随安装包一起装，解开后也在 files/voice，内容一样，更新上来直接用。
 */
final class VoicePack {
    private final File dir, zip, tmp;
    private final Fetch fetch = new Fetch();
    private JSONObject files = new JSONObject();
    JSONArray voices = new JSONArray();
    private String url = "", sha = "";
    private long bytes;
    private volatile boolean have, downloading, unpacking;
    private volatile long got;
    private volatile String error = "";

    VoicePack(Context c) {
        File base = c.getApplicationContext().getFilesDir();
        dir = new File(base, "voice"); zip = new File(base, "voice.zip"); tmp = new File(base, "voice.tmp");
        try (InputStream in = c.getAssets().open("voice-pack.json")) {
            JSONObject j = new JSONObject(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            files = j.getJSONObject("files"); voices = j.getJSONArray("voices");
            url = j.getString("url"); sha = j.getString("sha256"); bytes = j.getLong("bytes");
        } catch (IOException | JSONException ignored) {} // 没带清单编译出来的包：只用系统声音
        have = whole(dir);
    }

    private File part() { return new File(zip.getPath() + ".part"); }
    boolean have() { return have; }

    /** 清单里的文件都在。声音文件每次重做大小会差一点，有就行 */
    private boolean whole(File d) {
        if (files.length() == 0) return false;
        for (Iterator<String> i = files.keys(); i.hasNext(); ) {
            String k = i.next();
            long n = new File(d, k).length();
            if (k.endsWith(".mtv") ? n == 0 : n != files.optLong(k, -1)) return false;
        }
        return true;
    }

    void info(JSONObject j) throws JSONException {
        long here = downloading ? got : Math.max(zip.length(), part().length());
        j.put("have", have).put("can", bytes > 0).put("downloading", downloading).put("unpacking", unpacking)
            .put("fraction", bytes > 0 ? here / (double) bytes : 0).put("bytes", bytes).put("downErr", error);
    }

    void download(boolean go) {
        if (!go) { fetch.stop(); downloading = false; return; }
        if (downloading || unpacking || have || bytes == 0) return;
        downloading = true; error = "";
        fetch.start("voice-download", on -> {
            try {
                if (zip.length() != bytes) {
                    if (dir.getParentFile().getUsableSpace() < bytes * 3) throw new IllegalStateException("平板空间不够，要先腾出一些");
                    Fetch.get(url, part(), zip, bytes, sha, on, n -> got = n);
                    if (!on.getAsBoolean()) return;
                }
                if (!on.getAsBoolean()) return;
                got = bytes; unpacking = true;
                wipe(tmp);
                unzip();
                if (!whole(tmp)) throw new IOException("unpack");
                wipe(dir);
                if (!tmp.renameTo(dir)) throw new IOException("rename");
                zip.delete();
                have = true;
            } catch (IllegalStateException e) { error = e.getMessage();
            } catch (IOException e) {
                if (unpacking) { wipe(tmp); zip.delete(); error = "存不进去"; }
                else if (on.getAsBoolean()) error = "没下载下来，检查一下网络";
            } finally { unpacking = false; if (on.getAsBoolean()) downloading = false; }
        });
    }

    private void unzip() throws IOException {
        try (ZipInputStream in = new ZipInputStream(new BufferedInputStream(new FileInputStream(zip), 1 << 16))) {
            byte[] b = new byte[1 << 16];
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
                if (e.isDirectory()) continue;
                File f = new File(tmp, e.getName());
                if (!f.getCanonicalPath().startsWith(tmp.getCanonicalPath() + File.separator)) throw new IOException("path");
                f.getParentFile().mkdirs();
                try (OutputStream o = new FileOutputStream(f)) { for (int n; (n = in.read(b)) > 0; ) o.write(b, 0, n); }
            }
        }
    }

    /** 自己做的声音在别处（files/myvoices），不会删 */
    void remove() {
        if (unpacking) return;
        fetch.stop(); downloading = false; have = false;
        fetch.start("voice-remove", on -> { wipe(dir); wipe(tmp); zip.delete(); part().delete(); });
    }

    private static void wipe(File f) { File[] l = f.listFiles(); if (l != null) for (File x : l) wipe(x); f.delete(); }
}
