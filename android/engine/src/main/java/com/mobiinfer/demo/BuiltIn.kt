package com.mobiinfer.demo

import android.app.ActivityManager
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 话匣子用的入口：下载、切换模型，载入、开关本地接口（只监听 127.0.0.1）。
 * 引擎的本地接口只支持专家混合模型，所以只提供这一类；内存里同时只放一个。
 */
object BuiltIn {
    const val PORT = 18765
    private const val MIN_FREE = 10L shl 30 // Qwen4 约占 13 GB；可用内存比这还少，多半是 MobiInfer 里也载着一份
    private const val BROKEN = "新引擎用不了。重新打开话匣子就会换回自带的"
    private const val SPARE = 3L shl 30     // 下完模型至少给平板留这么多空间
    /** 列出来的模型，按这个顺序；更新引擎后多出来的新模型接在后面 */
    private val OFFER = listOf("qwen4-35b-a3b-q2k", "qwen4-35b-a3b-q40", "minicpm5-15b-a2.5b-q3k-compact", "q2k-full", "minicpm-v-4_7", "sage-a1.5")
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val lock = Mutex()
    /** 每次启动 App 换一个，别的 App 连不进来 */
    @JvmField val key: String = java.util.UUID.randomUUID().toString()
    @Volatile private var error = ""
    @Volatile private var busy = 0
    @Volatile private var freeBusy = false

    @JvmStatic
    fun init(c: Context) {
        if (LlamaEngine.getInstanceOrNull() != null) return
        val app = c.applicationContext
        EngineUpdate.libDir(app) // 先定下用哪个引擎，模型清单跟着它走
        ModelPrefsStore.seedDeviceDefaults(app) // 按机型和内存定默认内存上限，要在别的设置写入之前
        ModelPrefsStore.setKvSnapshotEnabled(app, false) // 不把对话的中间状态写到磁盘：删了的对话不该还留着
        CriticalLog.install(app)
        LlamaEngine.getInstance(app)
    }

    private fun prefs(c: Context) = c.getSharedPreferences("engine", Context.MODE_PRIVATE)
    // 引擎还没探测完时先按有 NPU 算，不然会短暂列出 CPU 版
    private fun find(id: String?): ModelInfo? = ModelInfo.findModelFor(id, if (LlamaEngine.isBackendProbed()) LlamaEngine.getActiveBackend() else RuntimeBackend.NPU_HEXAGON)
    private fun model(c: Context): ModelInfo = find(prefs(c).getString("model", null)) ?: find(ModelInfo.DEFAULT_MODEL.id) ?: ModelInfo.DEFAULT_MODEL
    private fun choose(c: Context, id: String) = prefs(c).edit().putString("model", id).apply()

    private fun models(): List<ModelInfo> {
        val old = ModelInfo.BUNDLED.map { it.id }.toSet()
        return OFFER.mapNotNull { find(it) } + ModelInfo.AVAILABLE_MODELS.filter { it.id !in old && it.expertsDirectory != null && !it.isImage && !it.isTts }
    }

    /** 会读几十个文件的状态，别在主线程调 */
    @JvmStatic
    fun info(c: Context): JSONObject {
        val e = LlamaEngine.getInstanceOrNull()
        val probed = LlamaEngine.isBackendProbed()
        if (probed && !loading) { if (LlamaEngine.getActiveBackend().isHexagonNpu) EngineUpdate.idle(c) else if (EngineUpdate.failed(c)) error = BROKEN }
        val m = model(c)
        val d = ModelDownloadController.status.value
        val running = (d as? ModelDownloadController.Status.Running)?.modelId
        fun have(x: ModelInfo) = probed && running != x.id && LlamaEngine.modelsExist(c, x)
        val j = JSONObject()
        j.put("models", JSONArray(models().map { x ->
            val got = have(x)
            JSONObject().put("id", x.id).put("name", x.displayName).put("bytes", x.totalBytes).put("vision", x.mmprojFileName != null).put("have", got).put("downloading", running == x.id)
                .put("fraction", if (running == x.id) (d as ModelDownloadController.Status.Running).fraction.toDouble() else if (probed && !got) (LlamaEngine.partialDownloadProgress(c, x)?.fraction ?: 0f).toDouble() else 0.0)
        }))
        j.put("sel", m.id)
        j.put("engine", EngineUpdate.info(c))
        val have = have(m)
        j.put("state", when {
            !probed || busy > 0 -> "loading"
            (e?.localApiPortFlow?.value ?: 0) > 0 -> "ready"
            else -> "stopped"
        })
        j.put("npu", !probed || LlamaEngine.getActiveBackend().isHexagonNpu)
        j.put("have", have)
        j.put("error", error)
        j.put("canFree", ResidualAdapterManager.isApplicableModelId(m.id))
        j.put("free", LlamaEngine.isResidualAdapterEnabled(c, m.id))
        j.put("freeBusy", freeBusy)
        j.put("downloading", running != null)
        if (d is ModelDownloadController.Status.Running) j.put("fraction", d.fraction.toDouble()).put("message", d.message)
        if (d is ModelDownloadController.Status.Failed) j.put("downloadError", d.message)
        return j
    }

    @JvmStatic
    fun download(c: Context, id: String) {
        val app = c.applicationContext
        if (downloading()) return
        error = ""
        scope.launch {
            try {
                val m = checkNotNull(find(id))
                val need = m.totalBytes - (LlamaEngine.partialDownloadProgress(app, m)?.let { (it.fraction * m.totalBytes).toLong() } ?: 0L) + SPARE
                check(app.filesDir.usableSpace > need) { "平板空间不够，要先腾出一些" }
                if (!LlamaEngine.modelsExist(app, model(app))) choose(app, id) // 一个能用的都没有：下好就用它
                ModelDownloadService.start(app, id)
            } catch (t: Throwable) { error = t.message ?: t.javaClass.simpleName }
        }
    }

    @JvmStatic fun pause(c: Context) = ModelDownloadService.pause(c)
    @JvmStatic fun downloading() = ModelDownloadController.isRunning

    private fun run(block: suspend () -> Unit) {
        synchronized(this) { busy++ }
        scope.launch {
            try { lock.withLock { block() } }
            catch (t: Throwable) { error = t.message ?: t.javaClass.simpleName }
            finally { synchronized(this@BuiltIn) { busy-- } }
        }
    }

    /** 载入模型并开接口；结果看 info() */
    @JvmStatic
    fun start(c: Context) {
        val app = c.applicationContext
        error = ""
        run { load(app) }
    }

    /** 换成另一个已下载的模型：先放掉现在的再载入 */
    @JvmStatic
    fun use(c: Context, id: String) {
        val app = c.applicationContext
        if (find(id) == null) return
        error = ""
        choose(app, id)
        run {
            LlamaEngine.getInstance(app).let { it.stopLocalApi(); it.unloadModel() }
            load(app)
        }
    }

    @Volatile private var loading = false

    private suspend fun load(app: Context) {
        val e = LlamaEngine.getInstance(app)
        try {
            loading = true
            LlamaEngine.awaitBackendProbed()
            if (e.localApiPortFlow.value > 0) return
            val m = model(app)
            // 下面三样不是引擎的问题，试用新引擎时也不算它失败
            check(LlamaEngine.modelsExist(app, m)) { "模型还没下载完" }
            val mem = ActivityManager.MemoryInfo()
            app.getSystemService(ActivityManager::class.java).getMemoryInfo(mem)
            check(e.isModelLoaded || mem.availMem >= minOf(MIN_FREE, m.totalBytes)) { "内存不够。如果 MobiInfer 里也载着模型，先去那边停掉" }
            EngineUpdate.begin(app)
            try {
                check(LlamaEngine.getActiveBackend().isHexagonNpu) { "这台设备的 NPU 用不了" }
                LlamaEngine.setSelectedModel(app, m.id)
                e.prepareLocalApiModel(m)
                val p = e.startLocalApi(PORT, key, false)
                check(p > 0) { "接口没开成（$p）" }
                if (EngineUpdate.trial(app)) { selfTest(); EngineUpdate.passed(app) }
            } catch (t: Throwable) {
                if (!EngineUpdate.trial(app)) throw t
                runCatching { e.stopLocalApi(); e.unloadModel() }
                EngineUpdate.failed(app)
                throw IllegalStateException(BROKEN, t)
            }
        } finally { loading = false }
    }

    /** 新引擎第一次用：真的答一句才算能用 */
    private fun selfTest() {
        val h = URL("http://127.0.0.1:$PORT/v1/chat/completions").openConnection() as HttpURLConnection
        try {
            h.connectTimeout = 3000; h.readTimeout = 60000; h.doOutput = true
            h.setRequestProperty("Content-Type", "application/json"); h.setRequestProperty("Authorization", "Bearer $key")
            h.outputStream.write("""{"messages":[{"role":"user","content":"只回答数字：3+4=?"}],"max_tokens":16,"temperature":0,"chat_template_kwargs":{"enable_thinking":false}}""".toByteArray())
            check(h.responseCode == 200) { "新引擎自检没通过（${h.responseCode}）" }
            val s = JSONObject(h.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)).getJSONArray("choices").getJSONObject(0).getJSONObject("message").optString("content")
            check("7" in s) { "新引擎自检没通过" }
        } finally { h.disconnect() }
    }

    /** 关接口并把模型从内存里放掉 */
    @JvmStatic
    fun stop() {
        val e = LlamaEngine.getInstanceOrNull() ?: return
        error = ""
        run { e.stopLocalApi(); e.unloadModel() }
    }

    /** “无限制”补丁（约 1.3 MB，第一次打开时下载）；载着模型时马上生效 */
    @JvmStatic
    fun setFree(c: Context, on: Boolean) {
        val app = c.applicationContext
        if (freeBusy) return
        freeBusy = true; error = ""
        scope.launch {
            try {
                val id = model(app).id
                val file = if (on) ResidualAdapterManager.ensureDownloaded(app, id).absolutePath else null
                val ok = LlamaEngine.getInstance(app).applyResidualAdapterLive(id, on, file)
                check(ok) { "“无限制”没切换成功" }
                LlamaEngine.setResidualAdapterEnabledPref(app, id, on)
            } catch (t: Throwable) { error = t.message ?: t.javaClass.simpleName }
            finally { freeBusy = false }
        }
    }

    /** 删掉模型文件，腾出空间 */
    @JvmStatic
    fun remove(c: Context, id: String) {
        val app = c.applicationContext
        if (ModelDownloadController.runningModelId() == id) return
        error = ""
        run {
            val m = find(id) ?: return@run
            if (m.id == model(app).id) LlamaEngine.getInstanceOrNull()?.let { it.stopLocalApi(); it.unloadModel() }
            check(File(LlamaEngine.modelDirFor(app, m)).deleteRecursively()) { "没删干净，再试一次" }
            if (m.id == model(app).id) models().firstOrNull { LlamaEngine.modelsExist(app, it) }?.let { choose(app, it.id) } // 还有别的就换过去
        }
    }

    @JvmStatic fun trim(level: Int) = MoeMemoryPressure.onTrimMemory(level)
}
