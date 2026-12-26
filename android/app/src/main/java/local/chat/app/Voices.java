package local.chat.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

/**
 * 有哪些声音、中文和日语各用哪个。自带的在语音包里（见 VoicePack），
 * 自己录的在 files/myvoices：一个 .mtv（音色）配一个 .json（名字、语言、录音原文），更新 App 不会丢。都在主线程用。
 */
final class Voices {
    static final class One {
        final String id, lang, text; String name; final boolean mine;
        One(String id, String lang, String name, String text, boolean mine) { this.id = id; this.lang = lang; this.name = name; this.text = text; this.mine = mine; }
    }

    private final Context app;
    private final List<One> all = new java.util.concurrent.CopyOnWriteArrayList<>(); // 网页那边的线程也会读

    Voices(Context c, JSONArray a) {
        app = c.getApplicationContext();
        try {
            for (int i = 0; i < a.length(); i++) { JSONObject j = a.getJSONObject(i); all.add(new One(j.getString("id"), j.getString("lang"), j.getString("name"), j.getString("text"), false)); }
        } catch (Exception e) { all.clear(); }
        if (all.isEmpty()) return; // 没带清单编译出来的包：只用系统声音
        File[] l = mine().listFiles((d, n) -> n.endsWith(".json"));
        if (l == null) return;
        java.util.Arrays.sort(l); // 文件名里是时间，按先后排
        for (File f : l) try {
            JSONObject j = new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            String id = f.getName().replace(".json", "");
            if (new File(mine(), id + ".mtv").length() > 0) all.add(new One(id, j.getString("lang"), j.getString("name"), j.getString("text"), true));
        } catch (Exception ignored) {}
    }

    private File mine() { return new File(app.getFilesDir(), "myvoices"); }
    private SharedPreferences prefs() { return app.getSharedPreferences("voice", Context.MODE_PRIVATE); }

    boolean any() { return !all.isEmpty(); }

    One get(String id) { for (One o : all) if (o.id.equals(id)) return o; return null; }

    /** 这种语言现在用哪个；没选过或选的已删掉就用姐姐。英文跟着中文的声音 */
    One chosen(String lang) {
        String l = "ja".equals(lang) ? "ja" : "zh";
        One o = get(prefs().getString("use-" + l, ""));
        return o != null && o.lang.equals(l) ? o : get("jiejie-" + l);
    }

    void choose(String id) { One o = get(id); if (o != null) prefs().edit().putString("use-" + o.lang, id).apply(); }

    /** 新声音的文件放哪里 */
    File file(String id) { mine().mkdirs(); return new File(mine(), id + ".mtv"); }

    void add(String id, String lang, String text) throws Exception {
        int n = 1;
        for (boolean again = true; again; ) { again = false; for (One o : all) if (o.name.equals("我的声音 " + n)) { n++; again = true; } }
        One o = new One(id, lang, "我的声音 " + n, text, true);
        save(o);
        all.add(o);
    }

    private void save(One o) throws Exception {
        JSONObject j = new JSONObject().put("name", o.name).put("lang", o.lang).put("text", o.text);
        File t = new File(mine(), o.id + ".tmp"); // 先写好再换上，写到一半断电也不会坏
        Files.write(t.toPath(), j.toString().getBytes(StandardCharsets.UTF_8));
        if (!t.renameTo(new File(mine(), o.id + ".json"))) throw new IOException("存不进去");
    }

    void rename(String id, String name) {
        One o = get(id);
        name = name.trim();
        if (o == null || !o.mine || name.isEmpty()) return;
        o.name = name.length() > 20 ? name.substring(0, 20) : name;
        try { save(o); } catch (Exception ignored) {}
    }

    void remove(String id) {
        One o = get(id);
        if (o == null || !o.mine) return;
        all.remove(o);
        new File(mine(), id + ".json").delete();
        new File(mine(), id + ".mtv").delete();
    }

    /** 告诉语音进程用哪个声音 */
    void fill(Bundle b, String lang) {
        One o = chosen(lang);
        b.putString("vpath", (o.mine ? new File(mine(), o.id + ".mtv") : new File(app.getFilesDir(), "voice/voices/" + o.id + ".mtv")).getPath());
        b.putString("vtext", o.text); b.putString("vlang", o.lang);
    }

    void info(JSONObject j) throws Exception {
        JSONArray a = new JSONArray();
        for (One o : all) a.put(new JSONObject().put("id", o.id).put("lang", o.lang).put("name", o.name).put("mine", o.mine));
        j.put("list", a);
        if (any()) j.put("zh", chosen("zh").id).put("ja", chosen("ja").id);
    }
}
