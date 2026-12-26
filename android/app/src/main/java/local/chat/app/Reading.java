package local.chat.app;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 把要念的文字整理好：切成句子，数字改写成汉字（合成声音直接念长数字会漏字） */
final class Reading {
    private static final String END = "。！？!?；;\n", CLOSE = "。！？!?”」』）)…", COMMA = "，、,：:";
    private static final int SHORT = 6, LONG = 70;

    private Reading() {}

    /** 切成一句一句：太短的跟后一句并在一起，太长的在逗号处分开 */
    static List<String> split(String text) {
        List<String> raw = new ArrayList<>();
        int from = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            boolean dot = c == '.' && (i + 1 >= text.length() || Character.isWhitespace(text.charAt(i + 1))); // 英文句号
            if (END.indexOf(c) < 0 && !dot) continue;
            while (i + 1 < text.length() && CLOSE.indexOf(text.charAt(i + 1)) >= 0) i++;
            raw.add(text.substring(from, i + 1));
            from = i + 1;
        }
        raw.add(text.substring(from));
        List<String> out = new ArrayList<>();
        StringBuilder b = new StringBuilder();
        for (String s : raw) {
            s = s.trim();
            if (!s.matches("(?s).*[\\p{L}\\p{N}].*")) continue;
            if (b.length() > 0 && b.length() + s.length() > LONG) { out.add(b.toString()); b.setLength(0); }
            while (s.length() > LONG) {
                int cut = -1;
                for (int i = LONG - 1; i > 15 && cut < 0; i--) if (COMMA.indexOf(s.charAt(i)) >= 0 || s.charAt(i) == ' ') cut = i + 1;
                if (cut < 0) { cut = LONG; if (Character.isHighSurrogate(s.charAt(cut - 1))) cut--; }
                out.add(s.substring(0, cut).trim());
                s = s.substring(cut).trim();
            }
            b.append(s);
            if (b.length() >= SHORT) { out.add(b.toString()); b.setLength(0); }
        }
        if (b.length() > 0) out.add(b.toString());
        return out;
    }

    /** 大约要念几秒，用来估计先攒多少声音再开始播 */
    static double seconds(String s, String lang) { return 0.6 + s.length() * ("en".equals(lang) ? 0.075 : 0.2); }

    private static final String[] D = {"零", "一", "二", "三", "四", "五", "六", "七", "八", "九"};

    static String normalize(String s, String lang) {
        s = s.replaceAll("[*#`_~|<>]", "").replace('\n', ' ');
        if (!"zh".equals(lang) && !"ja".equals(lang)) return s.trim();
        final boolean ja = "ja".equals(lang);
        StringBuilder w = new StringBuilder();
        for (char c : s.toCharArray()) w.append(c >= '０' && c <= '９' ? (char) (c - '０' + '0') : c == '％' ? '%' : c); // 全角数字
        s = w.toString().replaceAll("(?<=\\d),(?=\\d{3}(?!\\d))", "").replaceAll("°C|℃", "度");
        s = sub(s, "(?<![\\d.])(\\d{1,2})[:：](\\d{2})(?![\\d:：])", m -> num(m.group(1), ja) + (ja ? "時" : "点") + ("00".equals(m.group(2)) ? "" : (ja || m.group(2).charAt(0) != '0' ? "" : "零") + num(m.group(2), ja) + "分"));
        // 3-12度、3~12 度：念“到”；日期 2026-12-23 这种不碰
        s = sub(s, "(?<![\\d.\\-])(-?\\d+(?:\\.\\d+)?)\\s*[-~～–—]\\s*(\\d+(?:\\.\\d+)?)(?=\\s*(?:度|%|元|块|个|人|天|年|月|日|号|点|岁|米|公里|分|小时|円|時|歳|回|名))", m -> m.group(1) + (ja ? "から" : "到") + m.group(2));
        s = sub(s, "(?<![\\d.])-(\\d+(?:\\.\\d+)?)(?=\\s*度)", m -> (ja ? "マイナス" : "零下") + m.group(1));
        s = sub(s, "(?<![\\d.])(\\d+(?:\\.\\d+)?)\\s*%", m -> ja ? num(m.group(1), true) + "パーセント" : "百分之" + num(m.group(1), false));
        if (ja) return sub(s, "(?<![\\d.A-Za-z\\-])(\\d{4,}|\\d+\\.\\d+)(?![\\d.A-Za-z\\-])", m -> num(m.group(1), true)).trim(); // 日语短数字原样念得更准（12日、3つ）
        s = sub(s, "(?<!\\d)(\\d{4})(?=年)", m -> digits(m.group(1)));
        s = sub(s, "(?<![\\d.A-Za-z\\-])2(?=(?:个|次|天|位|只|条|本|张|杯|种|件|台|家|岁|点|周|句|遍|块|三个))", m -> "两");
        return sound(sub(s, "(?<![\\d.A-Za-z\\-])(\\d+(?:\\.\\d+)?)(?![\\d.A-Za-z\\-])", m -> num(m.group(1), false)).trim());
    }

    // 语音引擎会念错的，换成读音对的同音字
    private static final String[][] SOUND = {
        {"((.)\\2|[不][停断住])地(?=\\p{IsHan})(?![铁球方图址位区面点板下上里震])", "$1的"},
        {"(?<=[跑走睡坐站躺过活做干弄搞讲聊谈问答写画唱跳笑哭吃喝看听读学玩游飞打踢开穿戴住等找想忙累困饿渴冷热疼痛急气吓高乐美变起])得(?=\\p{IsHan})(?!到)", "的"},
        {"舒舒服服", "书书福福"}, {"高高兴兴", "高高幸幸"}, {"漂漂亮亮", "票票亮亮"}, {"暖暖和和", "暖暖活活"},
        {"教(?=[我你您他她它咱大])", "交"}, {"(?<=[一两三四五六七八九十几这那每])只(?=[^有是能要会好剩想得不为顾用在，。！？、]|$)", "支"},
    };

    /** “慢慢地走”“跑得快”里的地、得要念 de，引擎会念成 dì、dé：换成“的”。地方、土地、觉得、我得走了这些不动 */
    static String sound(String s) {
        for (String[] r : SOUND) s = s.replaceAll(r[0], r[1]);
        if (s.indexOf('地') < 0) return s;
        android.icu.text.BreakIterator it = android.icu.text.BreakIterator.getWordInstance(java.util.Locale.CHINA);
        it.setText(s);
        List<String> w = new ArrayList<>();
        for (int a = it.first(), b = it.next(); b != android.icu.text.BreakIterator.DONE; a = b, b = it.next()) w.add(s.substring(a, b));
        StringBuilder o = new StringBuilder();
        for (int i = 0; i < w.size(); i++) {
            String x = w.get(i), p = i > 0 ? w.get(i - 1) : "", n = i + 1 < w.size() ? w.get(i + 1) : "";
            boolean more = !n.isEmpty() && Character.isIdeographic(n.codePointAt(0));
            if (x.equals("地") && more && p.length() > 1 && Character.isIdeographic(p.codePointAt(0)) && !n.matches("[里上下很是的有都也在].*")) x = "的";
            o.append(x);
        }
        return o.toString();
    }

    private interface Fn { String of(Matcher m); }

    private static String sub(String s, String re, Fn f) {
        Matcher m = Pattern.compile(re).matcher(s);
        StringBuilder b = new StringBuilder();
        while (m.find()) m.appendReplacement(b, Matcher.quoteReplacement(f.of(m)));
        return m.appendTail(b).toString();
    }

    private static String digits(String s) {
        StringBuilder b = new StringBuilder();
        for (char c : s.toCharArray()) b.append(D[c - '0']);
        return b.toString();
    }

    private static String num(String s, boolean ja) {
        int dot = s.indexOf('.');
        String i = dot < 0 ? s : s.substring(0, dot);
        // 电话、编号：一个个念
        String head = i.length() > 1 && i.charAt(0) == '0' && dot < 0 && i.length() > 2 || i.length() > 12 || (i.length() == 11 && i.charAt(0) == '1') ? digits(i) : whole(Long.parseLong(i), ja);
        return dot < 0 ? head : head + (ja ? "点" : "点") + digits(s.substring(dot + 1));
    }

    private static String whole(long n, boolean ja) {
        if (n == 0) return "零";
        String[] big = {"", ja ? "万" : "万", ja ? "億" : "亿", ja ? "兆" : "万亿"};
        StringBuilder b = new StringBuilder();
        boolean gap = false;
        for (int g = 3; g >= 0; g--) {
            int part = (int) (n / (long) Math.pow(10000, g) % 10000);
            if (part == 0) { gap = b.length() > 0; continue; }
            if (!ja && b.length() > 0 && (gap || part < 1000)) b.append("零");
            b.append(four(part, ja)).append(big[g]);
            gap = false;
        }
        String r = b.toString();
        return !ja && r.startsWith("一十") ? r.substring(1) : r;
    }

    private static String four(int n, boolean ja) {
        String[] u = {"", "十", "百", "千"};
        StringBuilder b = new StringBuilder();
        boolean zero = false;
        for (int p = 3; p >= 0; p--) {
            int d = n / (int) Math.pow(10, p) % 10;
            if (d == 0) { zero = b.length() > 0; continue; }
            if (!ja && zero) b.append("零");
            zero = false;
            b.append(ja && d == 1 && p > 0 ? "" : D[d]).append(u[p]);
        }
        return b.toString();
    }
}
