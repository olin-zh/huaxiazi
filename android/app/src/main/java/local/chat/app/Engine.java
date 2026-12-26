package local.chat.app;

import android.content.Context;
import android.content.SharedPreferences;

import com.mobiinfer.demo.BuiltIn;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * 模型的状态和对话请求。两种运行方式，都是连 127.0.0.1 上的 OpenAI 格式接口：
 * builtin   内置引擎（engine 模块），打开 App 自动载入，切走一阵后释放内存；
 * mobiinfer 另一个 App（MobiInfer）的“本地 API 服务”，它不许别的 App 启动，没开时只能请用户过去点“启动”。
 */
final class Engine {
    static final String PKG = "com.mobiinfer.demo";

    // ready 可以用 · loading 正在载入 · stopped 连不上或没载入
    private static volatile String state = "stopped";
    private static volatile String model = "";
    private static volatile boolean vision;
    private static volatile boolean watching;
    private static Thread watch;

    private Engine() {}

    static SharedPreferences prefs(Context c) { return c.getSharedPreferences("engine", Context.MODE_PRIVATE); }

    static boolean builtin(Context c) { return !"mobiinfer".equals(prefs(c).getString("source", "builtin")); }

    /** MobiInfer 那边的端口；内置引擎固定用自己的 */
    static int port(Context c) { return prefs(c).getInt("port", 8080); }

    private static String base(Context c) { return "http://127.0.0.1:" + (builtin(c) ? BuiltIn.PORT : port(c)); }

    private static void auth(Context c, HttpURLConnection h) { if (builtin(c)) h.setRequestProperty("Authorization", "Bearer " + BuiltIn.key); }

    private static volatile JSONObject detail; // 内置引擎的下载进度等
    private static volatile boolean tried, off;  // tried 这次回到前台已自动载入过；off 用户手动停的，不自动载入

    static void setSource(Context c, String v) {
        boolean was = builtin(c);
        prefs(c).edit().putString("source", v).apply();
        if (was == builtin(c)) return;
        state = "stopped"; model = ""; tried = off = false;
        if (was) BuiltIn.stop();
        watch(c);
    }

    static void start(Context c) { off = false; tried = true; state = "loading"; BuiltIn.start(c); watch(c); }

    static void use(Context c, String id) { off = false; tried = true; state = "loading"; model = ""; BuiltIn.use(c, id); watch(c); }

    static void stop(Context c) { off = true; state = "loading"; BuiltIn.stop(); watch(c); }

    // ---- 切走一阵后释放内存 ----
    private static final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
    private static final Runnable release = new Runnable() {
        @Override public void run() {
            if (!live.isEmpty()) ui.postDelayed(this, 60000); // 还在回答，等会儿再看
            else if ("ready".equals(state)) { state = "stopped"; BuiltIn.stop(); }
        }
    };

    static int releaseMin(Context c) { return prefs(c).getInt("release", 10); }

    static void foreground(Context c) { ui.removeCallbacks(release); tried = false; watch(c); }

    static void background(Context c) {
        watching = false;
        if (builtin(c) && releaseMin(c) > 0) ui.postDelayed(release, releaseMin(c) * 60000L);
    }

    static JSONObject info(Context c) {
        JSONObject j = new JSONObject();
        try {
            j.put("state", state);
            j.put("port", port(c));
            j.put("model", model);
            j.put("vision", vision);
            j.put("installed", c.getPackageManager().getLaunchIntentForPackage(PKG) != null);
            j.put("source", builtin(c) ? "builtin" : "mobiinfer");
            j.put("release", releaseMin(c));
            if (builtin(c) && detail != null) j.put("b", detail);
        } catch (Exception ignored) {}
        return j;
    }

    private static volatile long quick; // 刚点过什么，这之前勤看一点

    private static boolean moving() {
        JSONObject d = detail, g = d == null ? null : d.optJSONObject("engine");
        String p = g == null ? "" : g.optString("phase");
        return System.currentTimeMillis() < quick || d != null && d.optBoolean("downloading") || !p.isEmpty() && !"ready".equals(p);
    }

    /** App 在前台时才看，切走就停 */
    static synchronized void watch(Context c) {
        final Context app = c.getApplicationContext();
        watching = true;
        quick = System.currentTimeMillis() + 10000;
        if (watch != null && watch.isAlive()) { watch.interrupt(); return; }
        watch = new Thread(() -> {
            while (watching) {
                check(app);
                try { Thread.sleep("ready".equals(state) && !moving() ? 4000 : 1200); } catch (InterruptedException ignored) {}
            }
        }, "engine-watch");
        watch.setDaemon(true);
        watch.start();
    }

    private static void check(Context c) {
        String base = base(c);
        try {
            if (builtin(c)) {
                BuiltIn.init(c);
                JSONObject d = BuiltIn.info(c);
                detail = d;
                String s = d.getString("state");
                if ("stopped".equals(s) && d.getBoolean("have") && !tried && !off) { tried = true; BuiltIn.start(c); s = "loading"; }
                if (!"ready".equals(s)) { state = s; return; }
            } else if (get(c, base + "/health") == null) { state = "stopped"; return; }
            if (!"ready".equals(state) || model.isEmpty()) {
                String s = get(c, base + "/v1/models");
                if (s != null) {
                    model = new JSONObject(s).getJSONArray("data").getJSONObject(0).optString("id");
                    vision = s.contains("\"multimodal\"");
                }
            }
            state = "ready";
        } catch (Exception e) { state = "stopped"; }
    }

    /** 正在写回答 */

    interface Out { void send(String type, String text); }

    private static final java.util.Map<Integer, HttpURLConnection> live = new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.Set<Integer> aborted = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * 发一次对话请求，边收边交给 out：data（一条流式数据）、error（原因）、end。
     * 由这里发而不是网页里 fetch：引擎的接口拒绝网页来源的请求，只给本机程序用。
     */
    static void chat(Context c, int id, String body, Out out) {
        new Thread(() -> {
            HttpURLConnection h = null;
            try {
                h = (HttpURLConnection) new URL(base(c) + "/v1/chat/completions").openConnection();
                live.put(id, h);
                h.setConnectTimeout(3000); h.setReadTimeout(180000);
                h.setRequestMethod("POST"); h.setDoOutput(true);
                h.setRequestProperty("Content-Type", "application/json");
                auth(c, h);
                h.getOutputStream().write(body.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                int code = h.getResponseCode();
                InputStream in = code == 200 ? h.getInputStream() : h.getErrorStream();
                try (java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8))) {
                    if (code != 200) {
                        StringBuilder b = new StringBuilder();
                        for (String l; (l = r.readLine()) != null && b.length() < 2000; ) b.append(l);
                        String why = b.toString();
                        try { why = new JSONObject(why).getJSONObject("error").getString("message"); } catch (Exception ignored) {}
                        out.send("error", "模型服务返回 " + code + "：" + why);
                    } else {
                        for (String l; !aborted.contains(id) && (l = r.readLine()) != null; )
                            if (l.startsWith("data:")) out.send("data", l.substring(5).trim());
                    }
                }
            } catch (Exception e) {
                if (!aborted.contains(id)) out.send("error", e instanceof java.net.ConnectException ? "connect" : String.valueOf(e.getMessage()));
            } finally {
                live.remove(id); aborted.remove(id);
                if (h != null) h.disconnect();
                out.send("end", "");
            }
        }, "chat-" + id).start();
    }

    /** 停止生成：断开连接，模型那边会跟着停 */
    static void abort(int id) {
        HttpURLConnection h = live.get(id);
        if (h == null) return;
        aborted.add(id);
        new Thread(h::disconnect).start();
    }

    private static String get(Context c, String url) throws Exception {
        HttpURLConnection h = (HttpURLConnection) new URL(url).openConnection();
        auth(c, h);
        h.setConnectTimeout(500); h.setReadTimeout(3000);
        try {
            if (h.getResponseCode() != 200) return null;
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            try (InputStream in = h.getInputStream()) {
                byte[] b = new byte[4096];
                for (int n; (n = in.read(b)) > 0; ) o.write(b, 0, n);
            }
            return o.toString("UTF-8");
        } finally { h.disconnect(); }
    }
}
