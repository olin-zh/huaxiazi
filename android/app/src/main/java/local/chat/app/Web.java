package local.chat.app;

import android.webkit.WebSettings;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 联网查资料：取一个公网网页的文字内容（或网页里的一张图），交给网页那边解析。
 * 只发 GET，不带 cookie；只取 https；不访问本机和内网地址（每次跳转都查），免得网页里的内容骗模型去碰家里的设备。
 */
final class Web {
    interface Out { void send(int status, String url, String body); }

    private static final int MAX = 1_500_000, MAX_PIC = 6_000_000;
    private static final ExecutorService pool = Executors.newCachedThreadPool();
    private static final Pattern CHARSET = Pattern.compile("charset\\s*=\\s*[\"']?([\\w-]+)", Pattern.CASE_INSENSITIVE);
    private static final Pattern PIC = Pattern.compile("^image/(png|jpeg|webp)", Pattern.CASE_INSENSITIVE);
    private static final Pattern JUNK = Pattern.compile("<(script|style|svg|noscript|iframe)\\b.*?</\\1\\s*>|<!--.*?-->", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    /** status：网站返回的代码；0 = 没连上，-1 = 不允许访问，-2 = 不是文字网页（或不是能看的图），-3 = 图太大。pic：取图，body 是 data:image/…;base64, */
    static void get(android.content.Context c, String url, String lang, boolean pic, Out out) {
        String ua = WebSettings.getDefaultUserAgent(c);
        pool.execute(() -> {
            String at = url;
            try {
                long end = System.currentTimeMillis() + 9000;
                for (int hop = 0; hop < 6; hop++) {
                    if (at.startsWith("http://")) at = "https://" + at.substring(7);
                    URL u = new URL(at);
                    if (!allowed(u)) { out.send(-1, at, ""); return; }
                    HttpURLConnection h = (HttpURLConnection) u.openConnection();
                    try {
                        h.setInstanceFollowRedirects(false);
                        h.setConnectTimeout(5000); h.setReadTimeout(6000);
                        h.setRequestProperty("User-Agent", ua);
                        h.setRequestProperty("Accept", pic ? "image/webp,image/png,image/jpeg;q=0.9" : "text/html,application/xhtml+xml,text/plain;q=0.9");
                        if (!pic) h.setRequestProperty("Accept-Language", lang);
                        int code = h.getResponseCode();
                        String to = h.getHeaderField("Location");
                        if (code >= 300 && code < 400 && to != null) { at = new URL(u, to).toString(); continue; }
                        String type = String.valueOf(h.getContentType());
                        if (pic) {
                            Matcher m = PIC.matcher(type);
                            if (code != 200 || !m.find()) { out.send(code == 200 ? -2 : code, at, ""); return; }
                            byte[] b = bytes(h.getInputStream(), MAX_PIC + 1, end);
                            if (b == null || b.length > MAX_PIC) { out.send(b == null ? 0 : -3, at, ""); return; }
                            out.send(200, at, "data:" + m.group().toLowerCase(java.util.Locale.ROOT) + ";base64," + java.util.Base64.getEncoder().encodeToString(b));
                            return;
                        }
                        if (!type.equals("null") && !type.contains("text/") && !type.contains("xml") && !type.contains("json")) { out.send(-2, at, ""); return; }
                        InputStream in = code < 400 ? h.getInputStream() : h.getErrorStream();
                        out.send(code, at, in == null ? "" : text(in, type, end));
                        return;
                    } finally { h.disconnect(); }
                }
                out.send(0, at, "");
            } catch (Exception e) { out.send(0, at, ""); }
        });
    }

    private static boolean allowed(URL u) throws java.net.UnknownHostException {
        if (!"https".equals(u.getProtocol()) || (u.getPort() != -1 && u.getPort() != 443) || u.getUserInfo() != null) return false;
        for (InetAddress a : InetAddress.getAllByName(u.getHost())) {
            byte[] b = a.getAddress();
            if (a.isLoopbackAddress() || a.isAnyLocalAddress() || a.isSiteLocalAddress() || a.isLinkLocalAddress() || a.isMulticastAddress()) return false;
            if (b.length == 4 && (b[0] & 0xff) == 100 && (b[1] & 0xc0) == 64) return false; // 100.64/10，Tailscale 等
            if (b.length == 4 && b[0] == 0) return false;
            if (b.length == 16 && (b[0] & 0xfe) == 0xfc) return false; // fc00::/7
        }
        return true;
    }

    /** 读到底；时间到了还没读完返回 null（半张图没有用） */
    private static byte[] bytes(InputStream in, int max, long end) throws java.io.IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] b = new byte[16384];
        for (int n; o.size() < max && (n = in.read(b)) > 0; ) { o.write(b, 0, n); if (System.currentTimeMillis() > end) return null; }
        return o.toByteArray();
    }

    private static String text(InputStream in, String type, long end) throws java.io.IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] b = new byte[16384];
        for (int n; o.size() < MAX && System.currentTimeMillis() < end && (n = in.read(b)) > 0; ) o.write(b, 0, n);
        byte[] all = o.toByteArray();
        Matcher m = CHARSET.matcher(type);
        String cs = m.find() ? m.group(1) : null;
        if (cs == null) {
            m = CHARSET.matcher(new String(all, 0, Math.min(all.length, 4096), java.nio.charset.StandardCharsets.ISO_8859_1));
            if (m.find()) cs = m.group(1);
        }
        Charset k = java.nio.charset.StandardCharsets.UTF_8;
        try { if (cs != null) k = Charset.forName(cs.equalsIgnoreCase("gb2312") ? "GBK" : cs); } catch (Exception ignored) {}
        String s = JUNK.matcher(new String(all, k)).replaceAll(" ");
        return s.length() > 500_000 ? s.substring(0, 500_000) : s;
    }
}
