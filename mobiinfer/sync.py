#!/usr/bin/env python3
"""从 MobiInfer 源码（src/）和官方安装包（apk/base.apk 解开的 apk/x）生成 android/engine 模块里的上游部分。
更新上游：换掉 src 和 apk/x（两者要同一版本），重跑本脚本；哪处补丁对不上会直接报错。"""
import pathlib, re, shutil
R = pathlib.Path(__file__).resolve().parent
S = R / "src/Android-App/MobiInfer-Android/app/src/main"
P = S / "java/com/mobiinfer/demo"
M = R.parent / "android/engine/src/upstream"   # 整个目录由本脚本生成，不要手改
FILES = """LlamaEngine AdpfPerformanceHint LocalApiForegroundService ModelDownloadService CpuFeatures CriticalLog DebugLogBridge
DownloadCleanupHelper HtpProbeLog LocalApiForegroundPolicy LocalApiTelemetry LocalNetworkAddress LocalServerChatClient
MainActivityLifecycleGuard MemoryPressureController ModelDownloadMirrors ModelInfo ModelPrefsStore ModelStorage
MoeMemoryPressure PrefillProgress ResidualAdapterManager RuntimeLogBuffer SamplingTemperature ServerFirstChatBridge
ApkMirrorSelector MoePackageVerify MoeProfile LocalApiSnippetBuilder ConversationStore ChatMessage
imagegen/ImagePromptMarker imagegen/ImageTool imagegen/SystemPrompts""".split()
OPEN = ("Intent(this, ModelManagerActivity::class.java).apply {", "(packageManager.getLaunchIntentForPackage(packageName) ?: Intent()).apply {")
PATCH = {
    "ModelDownloadService": [OPEN, ("acquire(30 * 60 * 1000L)", "acquire(3 * 60 * 60 * 1000L)")],   # 25 GB 半小时下不完
    "ModelStorage": [(" || ApkUpdater.isDownloading", "")],
    # 引擎库从 EngineUpdate 选的目录载入（自带的，或在 App 里更新的）；模型清单同理
    "LlamaEngine": [("LocaleManager.currentLanguage(context).tag", "java.util.Locale.getDefault().toLanguageTag()"),
        ("appContext.applicationInfo.nativeLibraryDir", "EngineUpdate.libDir(appContext)"),
        ('System.loadLibrary("ggml-cpu-$variant")', 'EngineUpdate.load(context, "ggml-cpu-$variant")'),
        ('System.loadLibrary("mobiinfer")', 'EngineUpdate.load(context, "mobiinfer")')],
    "ModelInfo": [("        val AVAILABLE_MODELS = listOf(", "        val BUNDLED: List<ModelInfo> = listOf("),
        ("        /**\n         * Retired catalog entries", "        val AVAILABLE_MODELS: List<ModelInfo> = EngineUpdate.catalogue(BUNDLED)\n\n        /**\n         * Retired catalog entries")],
    "ResidualAdapterManager": [("LocaleManager.currentLanguage(context).tag", "java.util.Locale.getDefault().toLanguageTag()")],
    "LocalApiForegroundService": [OPEN, ("getString(R.string.app_name)", "applicationInfo.loadLabel(packageManager).toString()")],
}
NOTE = "// Modified by huaxiazi (olin-zh/huaxiazi): see PATCH in mobiinfer/sync.py. Original: MobiInfer-Android.\n"
LIBS = """libggml-base libggml-cpu libggml-cpu-v86 libggml-hexagon libggml-htp-v79 libggml-htp-v81 libggml-vulkan libggml
libkleidiai libllama-common libllama libmobiinfer libmtmd libomni libomp""".split()

if M.exists(): shutil.rmtree(M)
J = M / "java/com/mobiinfer/demo"; J.mkdir(parents=True)
used = set()
for f in FILES:
    t = (P / f"{f}.kt").read_text()
    for a, b in PATCH.get(f, []):
        assert t.count(a) == 1, (f, a, t.count(a))
        t = t.replace(a, b)
    if f in PATCH: t = NOTE + t   # Apache-2.0 第 4(b) 条：改过的文件要注明
    used |= set(re.findall(r"R\.string\.(\w+)", t)) | set(re.findall(r'descriptionResName\w* = "(\w+)"', t))
    (J / f"{f}.kt").parent.mkdir(exist_ok=True)
    (J / f"{f}.kt").write_text(t)
g = (S.parents[1] / "build.gradle.kts").read_text()   # 自带引擎的版本，App 内更新时用来比新旧
code, name = re.search(r"versionCode = (\d+)", g)[1], re.search(r'versionName = "([^"]+)"', g)[1]
(J / "EngineVersion.kt").write_text(f'package com.mobiinfer.demo\n\nobject EngineVersion {{\n    const val CODE = {code}L\n    const val NAME = "{name}"\n}}\n')
for d in ("values", "values-en"):   # 只带用得到的文字
    out = []
    for x in sorted((S / "res" / d).glob("*.xml")):
        out += [m[0] for m in re.finditer(r'<string name="(\w+)"[^>]*>.*?</string>', x.read_text(), re.S) if m[1] in used and m[1] != "app_name"]
    (M / "res" / d).mkdir(parents=True)
    (M / "res" / d / "strings.xml").write_text('<?xml version="1.0" encoding="utf-8"?>\n<resources>\n' + "\n".join(out) + "\n</resources>\n")
L = M / "jniLibs/arm64-v8a"; L.mkdir(parents=True)
for l in LIBS: shutil.copy(R / f"apk/x/lib/arm64-v8a/{l}.so", L)
A = M / "assets/licenses"; A.mkdir(parents=True)
shutil.copy(R / "src/LICENSE", A / "MobiInfer-LICENSE.txt")
n = R / "src/THIRD_PARTY_NOTICES.md"
if n.exists(): shutil.copy(n, A)
print(len(FILES), "个源文件", len(LIBS), "个库", len(used), "条文字")
