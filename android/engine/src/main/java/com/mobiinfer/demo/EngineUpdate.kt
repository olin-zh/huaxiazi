package com.mobiinfer.demo

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import dalvik.system.DexClassLoader
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.lang.reflect.Modifier
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * 在 App 里直接换引擎：从 MobiInfer 官方发布页下载安装包，核对作者签名和接口，取出里面的引擎库和模型清单。
 * 换的是引擎库（.so）和清单，Kotlin 部分还是话匣子自带的；接口变了的版本会拒绝，要更新话匣子。
 * 下载过的版本留在平板上，和自带的之间可以随时换；0.5.10 是这套接口能用的最老版本。
 * 新引擎没通过自检之前算“试用”：一崩溃或连着两次没走完，下次启动自动退回自带的。
 */
object EngineUpdate {
    private const val MANIFEST = "https://github.com/IPADS-SAI/Mobiinfer-Android/releases/latest/download/update.json"
    private const val RELEASES = "https://api.github.com/repos/IPADS-SAI/Mobiinfer-Android/releases?per_page=10"
    private const val OLDEST = 28L // 0.5.10
    private const val PKG = "com.mobiinfer.demo"
    /** 上游作者的签名证书（SHA-256），0.5.10 和 0.5.11 都是它；换了证书就不认 */
    private const val SIGNER = "01e0352b9f352035d9908de007a05901cdc48f69eafda8a67a894336a5ac7630"
    private const val MAX_APK = 400L shl 20
    private val SKIP = Regex("libstable-diffusion|libimagegen|.*-impl|libggml-htp-img.*") // 画图和测试用的，不要

    private class Pick(val dir: File?, val name: String)

    @Volatile private var picked: Pick? = null
    @Volatile private var phase = ""      // checking / downloading / verifying / ready（装好了，重开后生效）
    @Volatile private var fraction = 0.0
    @Volatile private var error = ""
    @Volatile private var latest: JSONObject? = null
    @Volatile private var online = JSONArray() // 网上能下的各版本：name、bytes、urls

    private fun prefs(c: Context): SharedPreferences = c.getSharedPreferences("engineUpdate", Context.MODE_PRIVATE)
    private fun root(c: Context) = File(c.filesDir, "engine")
    private fun clear(p: SharedPreferences) = p.edit().remove("code").remove("name").remove("ok").remove("tries")

    // ---------- 启动时选用哪个引擎（每个进程只定一次） ----------
    @Synchronized
    private fun pick(c: Context): Pick = picked ?: choose(c.applicationContext).also { picked = it }

    private fun choose(c: Context): Pick {
        val p = prefs(c); val own = Pick(null, EngineVersion.NAME)
        val code = p.getLong("code", 0); val name = p.getString("name", "")!!; val dir = File(root(c), "v$code")
        val updated = p.getLong("own", EngineVersion.CODE) != EngineVersion.CODE // 选过之后话匣子又更新了
        if (updated) p.edit().remove("own").remove("bad").remove("notice").commit()
        val bad = p.getLong("bad", 0)
        root(c).listFiles()?.forEach { if (!it.name.matches(Regex("v\\d+")) || it.name == "v$bad" || it.name == "v${EngineVersion.CODE}") it.deleteRecursively() }
        if (code == 0L) return own
        val tries = p.getInt("tries", 0); val ok = p.getBoolean("ok", false)
        // 话匣子更新后自带的已经不比它旧，就用自带的；之后用户再特意选旧版，照他的
        if ((updated && code <= EngineVersion.CODE) || !File(dir, "libmobiinfer.so").exists()) { clear(p).commit(); return own }
        if (!ok && (tries >= 2 || (tries == 1 && crashed(c)))) {
            clear(p).putLong("bad", code).putString("notice", name).commit(); dir.deleteRecursively(); return own
        }
        if (!ok) p.edit().putInt("tries", tries + 1).commit()
        return Pick(dir, name)
    }

    private fun crashed(c: Context): Boolean = runCatching {
        val last = c.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(c.packageName, 0, 8).firstOrNull { it.processName == c.packageName }
        last?.reason in listOf(ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_ANR)
    }.getOrDefault(false)

    /** 正在试用、还没通过自检 */
    fun trial(c: Context) = pick(c).dir != null && !prefs(c).getBoolean("ok", false) && prefs(c).getLong("code", 0) != 0L
    /** 库载入、探测过了，还没到载模型：这时被系统关掉不算它的错 */
    fun idle(c: Context) { if (trial(c)) prefs(c).edit().putInt("tries", 0).commit() }
    fun begin(c: Context) { if (trial(c)) prefs(c).edit().putInt("tries", 1).commit() }
    fun passed(c: Context) { if (trial(c)) prefs(c).edit().putBoolean("ok", true).remove("notice").remove("bad").commit() }
    /** 试用失败：记下来，重开后用自带的 */
    fun failed(c: Context): Boolean {
        if (!trial(c)) return false
        val p = prefs(c)
        clear(p).putLong("bad", p.getLong("code", 0)).putString("notice", pick(c).name).commit()
        phase = "ready"
        return true
    }

    /** 平板上已有的版本（不含自带的） */
    private fun kept(c: Context): Map<String, Long> = root(c).listFiles().orEmpty().mapNotNull { d ->
        val code = d.name.removePrefix("v").toLongOrNull(); val n = File(d, "name.txt")
        if (code != null && n.exists() && code != prefs(c).getLong("bad", 0)) n.readText() to code else null
    }.toMap()

    /** 换成平板上已有的版本或自带的，重开后生效 */
    @JvmStatic
    @Synchronized
    fun select(c: Context, name: String) {
        if (phase != "") return
        if (name == EngineVersion.NAME) clear(prefs(c)).remove("notice").commit() else use(c, kept(c)[name] ?: return, name)
        phase = "ready"; error = ""
    }

    private fun use(c: Context, code: Long, name: String) =
        prefs(c).edit().putLong("code", code).putString("name", name).putBoolean("ok", false).putInt("tries", 0).putLong("own", EngineVersion.CODE).remove("notice").remove("bad").commit()

    // ---------- 给 LlamaEngine 和 ModelInfo 用（由 mobiinfer/sync.py 接上） ----------
    fun libDir(c: Context): String = pick(c).dir?.absolutePath ?: c.applicationInfo.nativeLibraryDir

    private val loaded = HashSet<String>()

    /** 依赖要自己按顺序先载入：不然系统会去自带的目录里找，新旧混用 */
    fun load(c: Context, name: String) {
        val dir = pick(c).dir ?: return System.loadLibrary(name)
        if (!File(dir, "lib$name.so").exists()) throw UnsatisfiedLinkError("lib$name.so not in engine package")
        loadFile(dir, "lib$name.so")
    }

    private fun loadFile(dir: File, file: String) {
        val f = File(dir, file)
        if (file in loaded || !f.exists()) return // 不在包里的是系统库
        val elf = Elf(f)
        elf.needed.forEach { loadFile(dir, it) }
        System.load(f.absolutePath)
        loaded += file
        loaded += elf.soname // ggml-cpu 的各个变体都叫 libggml-cpu.so，载了一个就不能再载另一个
    }

    /** 换过引擎的，模型清单也用它带来的 */
    fun catalogue(bundled: List<ModelInfo>): List<ModelInfo> {
        val f = File(picked?.dir ?: return bundled, "models.json")
        return runCatching { JSONArray(f.readText()).let { a -> List(a.length()) { model(a.getJSONObject(it)) } } }.getOrNull()?.takeIf { it.isNotEmpty() } ?: bundled
    }

    // ---------- 查新版、下载、核对 ----------
    @JvmStatic
    fun info(c: Context): JSONObject {
        val p = prefs(c); val now = pick(c)
        val j = JSONObject().put("name", now.name).put("own", now.dir == null).put("bundled", EngineVersion.NAME)
            .put("phase", phase).put("fraction", fraction).put("error", error).put("notice", p.getString("notice", ""))
        val here = kept(c)
        val list = LinkedHashMap<String, JSONObject>()
        for (i in 0 until online.length()) online.getJSONObject(i).let { list[it.getString("name")] = JSONObject().put("bytes", it.getLong("bytes")) }
        (here.keys + EngineVersion.NAME + now.name).forEach { list.getOrPut(it) { JSONObject() } }
        j.put("versions", JSONArray(list.entries.sortedByDescending { order(it.key) }.map { (n, v) -> v.put("name", n).put("own", n == EngineVersion.NAME).put("have", n == EngineVersion.NAME || n in here) }))
        latest?.let { j.put("latest", it).put("newer", it.getLong("code") > current(c)).put("bad", it.getLong("code") == p.getLong("bad", 0)) }
        return j
    }

    private fun current(c: Context) = maxOf(EngineVersion.CODE, if (pick(c).dir == null) 0 else prefs(c).getLong("code", 0))

    /** "0.5.11" → 可以比大小的数 */
    private fun order(name: String) = name.split(".").fold(0L) { a, x -> a * 1000 + (x.toLongOrNull() ?: 0) }

    /** 旧版本的清单：拿不到不要紧，只是不能换没下载过的旧版 */
    private fun releases(): JSONArray = runCatching {
        val h = open(RELEASES)
        val a = try { JSONArray(h.inputStream.use { it.readNBytes(4 shl 20) }.toString(Charsets.UTF_8)) } finally { h.disconnect() }
        val out = JSONArray()
        for (i in 0 until a.length()) {
            val r = a.getJSONObject(i); val name = r.getString("tag_name").removePrefix("v"); val files = r.getJSONArray("assets")
            if (r.optBoolean("draft") || r.optBoolean("prerelease") || !name.matches(Regex("[\\d.]+")) || order(name) < order("0.5.10")) continue
            for (k in 0 until files.length()) files.getJSONObject(k).let {
                if (it.getString("name") == "MobiInfer-Android-v$name.apk") out.put(JSONObject().put("name", name).put("bytes", it.getLong("size")).put("urls", JSONArray().put(it.getString("browser_download_url"))))
            }
        }
        out
    }.getOrDefault(JSONArray())

    private fun work(first: String, block: () -> Unit) {
        synchronized(this) {
            if (phase == "checking" || phase == "downloading" || phase == "verifying") return
            phase = first; error = ""; fraction = 0.0
        }
        Thread({
            try { block() } catch (t: Throwable) { phase = ""; error = t.message ?: t.javaClass.simpleName }
        }, "engine-update").start()
    }

    @JvmStatic
    fun check(c: Context) {
        if (phase == "ready") return
        work("checking") {
            val h = open(MANIFEST)
            val d = try { JSONObject(h.inputStream.use { it.readNBytes(1 shl 20) }.toString(Charsets.UTF_8)) }
                catch (e: java.io.IOException) { throw IllegalStateException("没查到新版本，检查一下网络", e) } finally { h.disconnect() }
            latest = JSONObject().put("code", d.getLong("versionCode")).put("name", d.getString("versionName")).put("bytes", d.getLong("sizeBytes"))
                .put("urls", d.getJSONArray("apkUrls")).put("notes", d.optJSONObject("notes")?.optString("zh") ?: "")
            online = releases()
            phase = ""
        }
    }

    /** 下载安装 [want] 这个版本（查过之后才有） */
    @JvmStatic
    fun install(c: Context, want: String) {
        val app = c.applicationContext
        val d = latest?.takeIf { it.getString("name") == want } ?: (0 until online.length()).map { online.getJSONObject(it) }.firstOrNull { it.getString("name") == want } ?: return
        if (phase == "ready") return
        work("downloading") {
            root(app).mkdirs()
            val apk = File(root(app), "new.apk"); val tmp = File(root(app), "new")
            try {
                val urls = d.getJSONArray("urls").let { a -> List(a.length()) { a.getString(it) } }.filter { it.startsWith("https://") }
                    .sortedBy { if ("github.com" in it) 0 else 1 }
                var last: Throwable? = IllegalStateException("没有下载地址")
                for (u in urls) { try { fetch(u, apk, d.getLong("bytes")); last = null; break } catch (e: java.io.IOException) { last = e } }
                if (last != null) throw IllegalStateException("没下载下来，检查一下网络", last)
                phase = "verifying"
                val code = verify(app, apk, want)
                tmp.deleteRecursively(); tmp.mkdirs()
                unpack(app, apk, tmp)
                File(tmp, "name.txt").writeText(want)
                val dir = File(root(app), "v$code")
                dir.deleteRecursively()
                check(tmp.renameTo(dir)) { "没装上，再试一次" }
                root(app).listFiles()?.forEach { if (it.name.startsWith("v") && it != dir && it != pick(app).dir) it.deleteRecursively() } // 每版约 80 MB，只留正在用的和刚下的
                use(app, code, want)
                phase = "ready"
            } finally { apk.delete(); tmp.deleteRecursively() }
        }
    }

    private fun open(url: String): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = 15000; readTimeout = 30000; instanceFollowRedirects = true
    }

    private fun fetch(url: String, to: File, bytes: Long) {
        val h = open(url)
        try {
            if (h.responseCode != 200) throw java.io.IOException("HTTP ${h.responseCode}")
            var n = 0L
            h.inputStream.use { i -> to.outputStream().use { o ->
                val b = ByteArray(1 shl 16)
                while (true) {
                    val k = i.read(b); if (k < 0) break
                    o.write(b, 0, k); n += k
                    if (n > MAX_APK) throw java.io.IOException("too large")
                    fraction = (n.toDouble() / bytes).coerceAtMost(1.0)
                }
            } }
            if (n != bytes) throw java.io.IOException("$n / $bytes")
        } finally { h.disconnect() }
    }

    /** 系统会按签名核对整个文件，改过一个字节都读不出证书 */
    private fun verify(c: Context, apk: File, want: String): Long {
        apk.setReadOnly()
        val i = c.packageManager.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNING_CERTIFICATES)
        val certs = i?.signingInfo?.apkContentsSigners.orEmpty().map { s -> MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) } }
        check(i != null && i.packageName == PKG && certs == listOf(SIGNER)) { "签名不是 MobiInfer 作者的，没有安装" }
        check(i.versionName == want && i.longVersionCode >= OLDEST) { "下载到的版本不对，没有安装" }
        return i.longVersionCode
    }

    private fun natives(k: Class<*>) = k.declaredMethods.filter { Modifier.isNative(it.modifiers) }
        .map { m -> "${m.name}(${m.parameterTypes.joinToString { it.name }})${m.returnType.name}" }.toSet()

    private fun unpack(c: Context, apk: File, dir: File) {
        val odd = "这个版本的接口变了，要先更新话匣子才能用"
        val dex = DexClassLoader(apk.path, null, null, Context::class.java.classLoader)
        val models = try {
            check(natives(Class.forName("$PKG.LlamaEngine", false, dex)).containsAll(natives(LlamaEngine::class.java)))
            val k = Class.forName("$PKG.ModelInfo", true, dex)
            val list = k.getDeclaredField("AVAILABLE_MODELS").apply { isAccessible = true }.get(null) as List<*>
            JSONArray(list.map { dump(it!!) }).also { a -> repeat(a.length()) { model(a.getJSONObject(it)) } } // 读得回来才算数
        } catch (t: Throwable) { throw IllegalStateException(odd, t) }
        File(dir, "models.json").writeText(models.toString())
        ZipFile(apk).use { z ->
            z.entries().asSequence().filter { it.name.startsWith("lib/arm64-v8a/") && it.name.endsWith(".so") }.forEach { e ->
                val name = File(e.name).name
                if (SKIP.matches(name.removeSuffix(".so"))) return@forEach
                val f = File(dir, name)
                z.getInputStream(e).use { i -> f.outputStream().use { i.copyTo(it) } }
                f.setReadOnly()
            }
        }
        check(File(dir, "libmobiinfer.so").exists() && dir.list()!!.any { it.startsWith("libggml-htp-v") }) { odd }
    }

    private fun dump(o: Any): JSONObject {
        val j = JSONObject()
        for (f in o.javaClass.declaredFields) {
            if (Modifier.isStatic(f.modifiers)) continue
            f.isAccessible = true
            val v = f.get(o) ?: continue
            j.put(f.name, when (v) { is String, is Number, is Boolean -> v; is List<*> -> JSONArray(v); is Map<*, *> -> JSONObject(v); else -> dump(v) })
        }
        return j
    }

    private fun model(j: JSONObject): ModelInfo {
        fun s(k: String, o: JSONObject = j) = if (o.has(k)) o.getString(k) else null
        fun n(k: String, o: JSONObject = j) = if (o.has(k)) o.getLong(k) else null
        val b = { k: String -> j.optBoolean(k) }
        return ModelInfo(
            id = j.getString("id"), displayName = j.getString("displayName"), descriptionResName = s("descriptionResName") ?: "", ggufFileName = j.getString("ggufFileName"),
            mmprojFileName = s("mmprojFileName"), acousticFileName = s("acousticFileName"), hfRepo = s("hfRepo"), msRepo = s("msRepo"),
            hfBranch = s("hfBranch") ?: "main", msBranch = s("msBranch") ?: "master",
            ggufRemoteName = s("ggufRemoteName"), mmprojRemoteName = s("mmprojRemoteName"), acousticRemoteName = s("acousticRemoteName"),
            directGgufUrl = s("directGgufUrl"), directMmprojUrl = s("directMmprojUrl"), directAcousticUrl = s("directAcousticUrl"),
            ggufMd5 = s("ggufMd5"), mmprojMd5 = s("mmprojMd5"), acousticMd5 = s("acousticMd5"),
            ggufBytes = n("ggufBytes"), mmprojBytes = n("mmprojBytes"), acousticBytes = n("acousticBytes"),
            imageMinTokens = j.optInt("imageMinTokens", -1), imageMaxTokens = j.optInt("imageMaxTokens", -1),
            defaultImageScaleFactor = j.optDouble("defaultImageScaleFactor", 0.5).toFloat(),
            expertsDirectory = s("expertsDirectory"), expertsLayerCount = j.optInt("expertsLayerCount", 40), expertsManifestSha256 = s("expertsManifestSha256"),
            draftFileName = s("draftFileName"), draftSha256 = s("draftSha256"), draftOptionalForInference = b("draftOptionalForInference"),
            supplementalDraftSha256 = s("supplementalDraftSha256"), mmprojSha256 = s("mmprojSha256"), mmprojOptionalForInference = b("mmprojOptionalForInference"),
            totalBytes = j.optLong("totalBytes"), bundleManifestFile = s("bundleManifestFile"),
            extraFiles = j.optJSONArray("extraFiles")?.let { a -> List(a.length()) { a.getString(it) } } ?: emptyList(),
            extraFileBytes = j.optJSONObject("extraFileBytes")?.let { m -> m.keys().asSequence().associateWith { m.getLong(it) } } ?: emptyMap(),
            defaultSteps = n("defaultSteps")?.toInt(), defaultCfg = if (j.has("defaultCfg")) j.getDouble("defaultCfg").toFloat() else null,
            storageDirName = s("storageDirName"), quant = s("quant") ?: "", retired = b("retired"),
        ) // standardVariant 是给没有 NPU 的设备用的，这里用不到
    }

    /** 只读出 .so 的名字和依赖 */
    private class Elf(f: File) {
        val needed = ArrayList<String>()
        var soname = f.name

        init {
            RandomAccessFile(f, "r").use { r ->
                val m = r.channel.map(FileChannel.MapMode.READ_ONLY, 0, r.length()).order(ByteOrder.LITTLE_ENDIAN)
                val phs = List(m.getShort(0x38).toInt()) { m.getLong(0x20).toInt() + it * m.getShort(0x36) }
                fun offset(v: Long) = phs.first { m.getInt(it) == 1 && v >= m.getLong(it + 16) && v < m.getLong(it + 16) + m.getLong(it + 32) }.let { (v - m.getLong(it + 16) + m.getLong(it + 8)).toInt() }
                val dyn = phs.first { m.getInt(it) == 2 }.let { p -> List((m.getLong(p + 32) / 16).toInt()) { i -> (m.getLong(p + 8).toInt() + i * 16).let { m.getLong(it) to m.getLong(it + 8) } } }.takeWhile { it.first != 0L }
                val str = offset(dyn.first { it.first == 5L }.second)
                fun text(at: Long): String { var e = str + at.toInt(); val b = StringBuilder(); while (m.get(e) != 0.toByte()) b.append(m.get(e++).toInt().toChar()); return b.toString() }
                dyn.forEach { (t, v) -> if (t == 1L) needed += text(v) else if (t == 14L) soname = text(v) }
            }
        }
    }
}
