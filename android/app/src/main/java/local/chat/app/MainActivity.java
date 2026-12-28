package local.chat.app;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.view.WindowInsets;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import com.mobiinfer.demo.BuiltIn;
import com.mobiinfer.demo.EngineUpdate;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * 一个网页窗口，界面在 assets/index.html。
 * 网页通过 window.Native 查模型状态、改设置，window.Voice 语音输入和朗读。
 * 模型由内置引擎或 MobiInfer 运行（Engine）。
 */
public class MainActivity extends Activity {
    private static final String HOME = "file:///android_asset/index.html";
    private static final int PICK_FILE = 1;
    private static final int ASK_MIC = 2;
    private static final int PICK_VOICE = 3;
    private WebView web;
    private android.widget.FrameLayout root;
    private ValueCallback<Uri[]> fileCb;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private Voice voice;
    private Hearing ear;
    private String micLang;
    private Maker maker;
    private String makeLang; // 录新声音时正在要麦克风权限
    private String pickLang; // 正在选要导入的音频
    private TextToSpeech tts;
    private boolean ttsReady;
    private Narrator narrator; // 自定义声音；关掉或出错时用系统声音

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);

        web = new WebView(this);
        root = new android.widget.FrameLayout(this);
        int bg = getSharedPreferences("ui", MODE_PRIVATE).getInt("bg", 0xff262d38); // 上次的主题底色，打开时不闪
        root.setBackgroundColor(bg);
        root.addView(web);
        setContentView(root);
        applyBars(bg, getSharedPreferences("ui", MODE_PRIVATE).getBoolean("light", false));
        // 新版安卓让 App 画满整个屏幕：给状态栏、导航栏、键盘留出位置；键盘高度告诉网页（键盘弹出时收起底栏）
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            android.graphics.Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            android.graphics.Insets ime = insets.getInsets(WindowInsets.Type.ime());
            v.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, ime.bottom));
            boolean kb = ime.bottom > bars.bottom + 50;
            web.evaluateJavascript("window.onKeyboard&&onKeyboard(" + kb + ")", null);
            return WindowInsets.CONSUMED;
        });
        getOnBackInvokedDispatcher().registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::goBack);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setTextZoom(100);
        web.setBackgroundColor(bg);
        web.addJavascriptInterface(new NativeApi(), "Native");
        narrator = new Narrator(this, new Narrator.Host() {
            @Override public void done(String id) { partDone(id); }
            @Override public void level(float v) { js("window.onSpeakLevel&&onSpeakLevel(" + v + ")"); }
            @Override public void fallback(List<String[]> rest) {
                for (String[] p : rest) systemPart(new Part(p[0], p[1], p[2].isEmpty() ? "x" : p[2], false));
            }
        });
        ear = new Hearing(this);
        voice = new Voice(this, ear, (type, text) -> js("window.onVoice&&onVoice(" + JSONObject.quote(type) + "," + JSONObject.quote(text) + ")"));
        maker = new Maker(this, narrator, (type, text) -> js("window.onMake&&onMake(" + JSONObject.quote(type) + "," + JSONObject.quote(text) + ")"));
        web.addJavascriptInterface(new VoiceApi(), "Voice");
        web.setWebViewClient(new WebViewClient() {
            // 回答里的链接交给系统浏览器
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if (u.toString().startsWith("file:///android_asset/")) return false;
                if ("https".equals(u.getScheme()) || "http".equals(u.getScheme()))
                    try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) {}
                return true;
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            // 加图片：用系统的选图界面
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (fileCb != null) fileCb.onReceiveValue(null);
                fileCb = cb;
                try { startActivityForResult(p.createIntent(), PICK_FILE); }
                catch (Exception e) { fileCb = null; return false; }
                return true;
            }
        });
        web.loadUrl(HOME);
    }

    // 状态栏、导航栏：画满屏幕时它们是透明的，露出底下 root 的颜色；浅色主题要把图标换成深色
    private void applyBars(int bg, boolean light) {
        android.view.WindowInsetsController c = getWindow().getInsetsController();
        if (c == null) return;
        int mask = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
        c.setSystemBarsAppearance(light ? mask : 0, mask);
    }

    private void js(String code) { ui.post(() -> web.evaluateJavascript(code, null)); }

    @Override
    public void onBackPressed() { goBack(); }

    // 先问网页：开着弹层就关掉、在对话页就回到列表；网页说没处理才退到后台
    private void goBack() {
        web.evaluateJavascript("!!(window.appBack&&appBack())", r -> { if (!"true".equals(r)) moveTaskToBack(true); });
    }

    @Override
    protected void onPause() {
        super.onPause();
        Engine.background(this);
        // 通话中切走：先让网页暂停通话。弹麦克风授权框也会走到这里，那不算切走
        if (micLang == null) js("window.onAppPause&&onAppPause()");
        voice.cancel();
        maker.quiet();
        if (maker.busy()) { maker.cancel(); js("window.onMake&&onMake('error','left')"); }
        waiting.clear();
        boolean mid = narrator.busy();
        narrator.hush(); narrator.background(true); ear.background(true);
        if (tts != null && tts.isSpeaking()) { tts.stop(); mid = true; }
        if (mid) spoken();
    }

    @Override
    protected void onResume() {
        super.onResume();
        Engine.foreground(this);
        narrator.background(false); ear.background(false);
        if (web != null) js("window.onResume&&onResume()");
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        BuiltIn.trim(level);
    }

    @Override
    protected void onDestroy() {
        if (tts != null) tts.shutdown();
        narrator.release(); ear.release();
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == PICK_VOICE) {
            String l = pickLang;
            pickLang = null;
            if (l != null && res == RESULT_OK && data != null && data.getData() != null) maker.open(data.getData(), l);
            return;
        }
        if (req == PICK_FILE && fileCb != null) {
            fileCb.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res, data));
            fileCb = null;
        }
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        if (req == ASK_MIC && makeLang != null) {
            String l = makeLang;
            makeLang = null;
            if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) maker.start(l); else js("window.onMake&&onMake('error','not-allowed')");
            return;
        }
        if (req != ASK_MIC || micLang == null) return;
        String lang = micLang;
        micLang = null;
        if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) voice.start(lang);
        else { js("window.onVoice&&onVoice('error','not-allowed')"); js("window.onVoice&&onVoice('end','')"); }
    }

    private void spoken() { js("window.onSpoken&&onSpoken()"); }

    // ---------- 朗读 ----------
    // 只用装在平板上的声音，不用要联网的声音：回答的文字不出平板
    private static class Part {
        final String text, lang, id; final boolean flush;
        Part(String text, String lang, String id, boolean flush) { this.text = text; this.lang = lang; this.id = id; this.flush = flush; }
    }
    private final List<Part> waiting = new ArrayList<>(); // 朗读组件还没准备好时先排着

    private void initTts() {
        if (tts != null) return;
        tts = new TextToSpeech(this, st -> ui.post(() -> {
            ttsReady = st == TextToSpeech.SUCCESS;
            if (!ttsReady) { // 朗读组件启动不了：告诉网页，别让通话卡在“念”；下次再重新启动它
                List<Part> lost = new ArrayList<>(waiting);
                waiting.clear();
                if (tts != null) { tts.shutdown(); tts = null; }
                for (Part p : lost) { js("window.onNoVoice&&onNoVoice(" + JSONObject.quote(p.lang) + ")"); partDone(p.id); }
                return;
            }
            tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                @Override public void onStart(String id) {}
                @Override public void onDone(String id) { partDone(id); }
                @Override public void onError(String id) { partDone(id); }
            });
            List<Part> w = new ArrayList<>(waiting);
            waiting.clear();
            for (Part p : w) systemPart(p);
        }));
    }

    // end = 普通朗读读完了；c数字 = 通话里的一句读完了
    private void partDone(String id) {
        if ("end".equals(id)) spoken();
        else if (id.startsWith("c")) js("window.onPart&&onPart(" + id.substring(1) + ")");
    }

    private android.speech.tts.Voice localVoice(String lang) {
        android.speech.tts.Voice best = null;
        try {
            for (android.speech.tts.Voice v : tts.getVoices()) {
                if (v.isNetworkConnectionRequired() || !v.getLocale().getLanguage().equals(lang)) continue;
                if (v.getFeatures() != null && v.getFeatures().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)) continue;
                if ("zh".equals(lang) && !"CN".equals(v.getLocale().getCountry())) continue;
                if (best == null || v.getQuality() > best.getQuality()
                        || (v.getQuality() == best.getQuality() && v.getName().compareTo(best.getName()) < 0)) best = v;
            }
        } catch (Exception ignored) {}
        return best;
    }

    private void speakPart(Part p) {
        if (p.flush) { waiting.clear(); if (tts != null) tts.stop(); narrator.hush(); }
        // 系统声音还在念前面的，就接着用它，免得两个声音叠在一起
        boolean sys = !waiting.isEmpty() || (tts != null && tts.isSpeaking());
        if (sys || !narrator.say(p.text, p.lang, p.id)) systemPart(p);
    }

    private void systemPart(Part p) {
        initTts();
        if (!ttsReady && waiting.size() < 200) { waiting.add(p); return; }
        android.speech.tts.Voice v = localVoice(p.lang);
        if (v == null) {
            js("window.onNoVoice&&onNoVoice(" + JSONObject.quote(p.lang) + ")");
            partDone(p.id);
            return;
        }
        tts.setVoice(v);
        if (tts.speak(p.text, p.flush ? TextToSpeech.QUEUE_FLUSH : TextToSpeech.QUEUE_ADD, null, p.id) != TextToSpeech.SUCCESS) partDone(p.id);
    }

    /** 有假名是日语，有汉字是中文，都没有是英语 */
    private static String langOf(String t) {
        if (t.matches("(?s).*[\\u3040-\\u30ff].*")) return "ja";
        return t.matches("(?s).*[\\u4e00-\\u9fff].*") ? "zh" : "en";
    }

    // 普通朗读：按句子切开，中日文混排时每句用对应的声音；同一种语言的句子并成一段。最后一段读完告诉网页
    private void say(String text) {
        List<String> parts = new ArrayList<>(), langs = new ArrayList<>();
        String last = null;
        for (String s : text.split("(?<=[。！？!?\\n])")) {
            if (!s.matches("(?s).*[\\p{L}\\p{N}].*")) continue;
            String l = langOf(s);
            // 日语里也有全是汉字的短句，前一句是日语就接着用日语；没有汉字假名的（数字、英文词）跟前一句
            if (last != null && ("en".equals(l) || ("ja".equals(last) && "zh".equals(l) && s.trim().length() <= 6))) l = last;
            int n = parts.size() - 1;
            if (l.equals(last) && parts.get(n).length() + s.length() <= 800) parts.set(n, parts.get(n) + s);
            else { parts.add(s); langs.add(l); }
            last = l;
        }
        if (parts.isEmpty()) { spoken(); return; }
        for (int i = 0; i < parts.size(); i++) speakPart(new Part(parts.get(i), langs.get(i), i == parts.size() - 1 ? "end" : "p" + i, i == 0));
    }

    /** window.Native：模型状态和设置 */
    private class NativeApi {
        @JavascriptInterface
        public String engine() {
            JSONObject j = Engine.info(MainActivity.this);
            try { j.put("voice", narrator.info()).put("ear", ear.info()); } catch (Exception ignored) {}
            return j.toString();
        }

        // ---- 自定义声音：用不用，结果看 engine().voice ----
        @JavascriptInterface
        public void useVoice(boolean on) { ui.post(() -> { narrator.hush(); narrator.use(on); }); }

        /** 换声音：编号里带着是哪种语言的 */
        @JavascriptInterface
        public void chooseVoice(String id) { ui.post(() -> { narrator.hush(); narrator.voices.choose(id); }); }

        @JavascriptInterface
        public void renameVoice(String id, String name) { ui.post(() -> narrator.voices.rename(id, name)); }

        @JavascriptInterface
        public void removeVoice(String id) { ui.post(() -> { narrator.hush(); narrator.voices.remove(id); }); }

        // ---- 语音包：下载、删除，结果看 engine().voice ----
        @JavascriptInterface
        public void downloadVoice(boolean go) { ui.post(() -> narrator.downloadPack(go)); }

        @JavascriptInterface
        public void removeVoicePack() { ui.post(() -> narrator.removePack()); }

        // ---- 自带的语音识别：用不用、下载、删除，结果看 engine().ear ----
        @JavascriptInterface
        public void useEar(boolean on) { ui.post(() -> ear.use(on)); }

        @JavascriptInterface
        public void downloadEar(boolean go) { ui.post(() -> ear.download(go)); }

        @JavascriptInterface
        public void removeEar() { ui.post(() -> ear.remove()); }

        // ---- 录一个新声音，进展经 onMake(类型, 内容) 送回 ----
        @JavascriptInterface
        public String makeLine(String lang) { return Maker.line(lang); }

        @JavascriptInterface
        public void makeStart(String lang) {
            ui.post(() -> {
                if (voice.active() || micLang != null || makeLang != null) { js("window.onMake&&onMake('error','busy')"); return; }
                narrator.hush();
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) maker.start(lang);
                else { makeLang = lang; requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, ASK_MIC); }
            });
        }

        @JavascriptInterface
        public void makeStop() { ui.post(() -> maker.stop()); }

        @JavascriptInterface
        public void makeCancel() { ui.post(() -> { makeLang = null; pickLang = null; maker.cancel(); }); }

        /** 导入：用系统的选文件界面选一个音频或视频 */
        @JavascriptInterface
        public void makePick(String lang) {
            ui.post(() -> {
                narrator.hush(); maker.quiet();
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"audio/*", "video/*"});
                pickLang = lang;
                try { startActivityForResult(i, PICK_VOICE); }
                catch (Exception e) { pickLang = null; js("window.onMake&&onMake('error','unreadable')"); }
            });
        }

        @JavascriptInterface
        public void makePlay(double from, double len) { ui.post(() -> { narrator.hush(); maker.play(from, len); }); }

        @JavascriptInterface
        public void makeUse(double from, double len) { ui.post(() -> maker.use(from, len)); }

        @JavascriptInterface
        public void makeText(String text) { ui.post(() -> maker.make(text)); }

        /** 发对话请求，结果经 onChat(id, 类型, 内容) 送回 */
        @JavascriptInterface
        public void chat(int id, String body) {
            Engine.chat(MainActivity.this, id, body, (type, text) -> js("window.onChat&&onChat(" + id + "," + JSONObject.quote(type) + "," + JSONObject.quote(text) + ")"));
        }

        @JavascriptInterface
        public void abort(int id) { Engine.abort(id); }

        /** 联网查资料：取一个网页，结果从 onFetch 回来 */
        @JavascriptInterface
        public void fetch(int id, String url, String lang) {
            Web.get(MainActivity.this, url, lang, false, (status, at, body) -> js("window.onFetch&&onFetch(" + id + "," + status + "," + JSONObject.quote(at) + "," + JSONObject.quote(body) + ")"));
        }

        /** 取网页里的一张图，结果也从 onFetch 回来 */
        @JavascriptInterface
        public void fetchImage(int id, String url) {
            Web.get(MainActivity.this, url, "", true, (status, at, body) -> js("window.onFetch&&onFetch(" + id + "," + status + "," + JSONObject.quote(at) + "," + JSONObject.quote(body) + ")"));
        }

        /** 改接口端口（和 MobiInfer 里填的一致） */
        @JavascriptInterface
        public void setPort(int port) {
            if (port < 1024 || port > 65535) return;
            Engine.prefs(MainActivity.this).edit().putInt("port", port).apply();
            Engine.watch(MainActivity.this);
        }

        /** 打开 MobiInfer，去那边启动本地 API；没装返回 false */
        @JavascriptInterface
        public boolean openEngine() {
            Intent i = getPackageManager().getLaunchIntentForPackage(Engine.PKG);
            if (i == null) return false;
            ui.post(() -> startActivity(i));
            return true;
        }

        /** 运行方式：builtin 内置引擎，mobiinfer 连 MobiInfer */
        @JavascriptInterface
        public void setSource(String v) { Engine.setSource(MainActivity.this, v); }

        // ---- 内置引擎：载入、释放、下载、删除，结果都看 engine() ----
        @JavascriptInterface
        public void startEngine() { Engine.start(MainActivity.this); }

        @JavascriptInterface
        public void stopEngine() { Engine.stop(MainActivity.this); }

        @JavascriptInterface
        public void downloadModel(boolean on, String id) {
            if (on) BuiltIn.download(MainActivity.this, id); else BuiltIn.pause(MainActivity.this);
            Engine.watch(MainActivity.this);
        }

        @JavascriptInterface
        public void removeModel(String id) { BuiltIn.remove(MainActivity.this, id); Engine.watch(MainActivity.this); }

        /** 换成另一个已下载的模型 */
        @JavascriptInterface
        public void useModel(String id) { Engine.use(MainActivity.this, id); }

        // ---- 更新引擎：查新版、下载安装某一版、换成已有的某一版，进度看 engine().b.engine；装好后要重开才生效 ----
        @JavascriptInterface
        public void checkEngine() { EngineUpdate.check(MainActivity.this); Engine.watch(MainActivity.this); }

        @JavascriptInterface
        public void updateEngine(String name) { EngineUpdate.install(MainActivity.this, name); Engine.watch(MainActivity.this); }

        @JavascriptInterface
        public void selectEngine(String name) { EngineUpdate.select(MainActivity.this, name); Engine.watch(MainActivity.this); }

        @JavascriptInterface
        public void restartApp() {
            ui.post(() -> {
                startActivity(Intent.makeRestartActivityTask(getComponentName()));
                android.os.Process.killProcess(android.os.Process.myPid());
            });
        }

        /** “无限制”补丁 */
        @JavascriptInterface
        public void setFree(boolean on) { BuiltIn.setFree(MainActivity.this, on); Engine.watch(MainActivity.this); }

        /** 切走几分钟后释放内存，0 = 不释放 */
        @JavascriptInterface
        public void setRelease(int min) { Engine.prefs(MainActivity.this).edit().putInt("release", min).apply(); }

        /** 通话时屏幕常亮 */
        @JavascriptInterface
        public void keepOn(boolean on) {
            int f = android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
            ui.post(() -> { narrator.hold(on); ear.hold(on); if (on) getWindow().addFlags(f); else getWindow().clearFlags(f); });
        }

        /** 系统的“文字转语音”设置：在那里下载朗读声音 */
        @JavascriptInterface
        public void ttsSettings() {
            ui.post(() -> { try { startActivity(new Intent("com.android.settings.TTS_SETTINGS")); } catch (Exception ignored) {} });
        }

        /** 系统现在是不是深色模式（网页组件的 prefers-color-scheme 跟的是 App 主题，不是系统） */
        @JavascriptInterface
        public boolean night() {
            return (getResources().getConfiguration().uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        }

        /** 换主题：底色（#rrggbb）和是不是浅色，用来改系统栏 */
        @JavascriptInterface
        public void setTheme(String hex, boolean light) {
            int c;
            try { c = 0xff000000 | Integer.parseInt(hex.replace("#", ""), 16); } catch (Exception e) { return; }
            getSharedPreferences("ui", MODE_PRIVATE).edit().putInt("bg", c).putBoolean("light", light).apply();
            ui.post(() -> { root.setBackgroundColor(c); web.setBackgroundColor(c); applyBars(c, light); });
        }
    }

    /** window.Voice：语音输入（自带的识别，配合系统语音识别）和朗读（自定义声音，用不了时系统文字转语音） */
    private class VoiceApi {
        @JavascriptInterface
        public void start(String lang) {
            ui.post(() -> {
                if (voice.active() || micLang != null) return;
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) voice.start(lang);
                else { micLang = lang; requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, ASK_MIC); }
            });
        }

        @JavascriptInterface
        public void stop() {
            ui.post(() -> {
                if (micLang != null) { micLang = null; js("window.onVoice&&onVoice('end','')"); }
                else voice.stop();
            });
        }

        @JavascriptInterface
        public void speak(String text) {
            ui.post(() -> { if (text != null && !text.isEmpty()) say(text.length() > 20000 ? text.substring(0, 20000) : text); });
        }

        /** 马上停止听，还没识别完的不要了 */
        @JavascriptInterface
        public void cancel() { ui.post(() -> { micLang = null; voice.cancel(); }); }

        /** 通话：排队念一句，念完回调 onPart(id) */
        @JavascriptInterface
        public void part(String text, String lang, int id) { ui.post(() -> speakPart(new Part(text, lang, "c" + id, false))); }

        /** 通话接通时先把自定义声音载好 */
        @JavascriptInterface
        public void warm(String lang) { ui.post(() -> { narrator.warm(lang); ear.warm(); }); }

        /** 下载本机识别语音包；返回空字符串表示已交给系统，否则是原因 */
        @JavascriptInterface
        public String download(String lang) {
            java.util.concurrent.FutureTask<String> t = new java.util.concurrent.FutureTask<>(() -> voice.download(lang));
            ui.post(t);
            try { return t.get(5, java.util.concurrent.TimeUnit.SECONDS); } catch (Exception e) { return "出错了：" + e.getMessage(); }
        }

        @JavascriptInterface
        public void hush() { ui.post(() -> { waiting.clear(); if (tts != null) tts.stop(); narrator.hush(); }); }
    }
}
