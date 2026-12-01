package com.tzk1986.libretvaz.data

import android.content.Context
import com.tzk1986.libretvaz.data.perf.PerfCore
import dalvik.system.DexClassLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * 方案C（用户 2026-12-01 批准 ABC）：TVBox type=3 spider jar 运行时。
 * DexClassLoader 加载 catvod spider，反射调 homeContent/homeVod/categoryContent/
 * detailContent/searchContent/playerContent，返回归一成 Apple JSON 形态喂 CmsParser——
 * 与方案B XmlCms 同一收口思想，下游解析链零改动。
 * 纯函数（jarSpec/jarMd5/classCandidates/normalizeResult/md5）可单测；类加载/反射留给装机实测。
 */
object SpiderEngine {

    // ---------- 纯逻辑（单测覆盖） ----------

    /** TVBox jar 字段多形态取首个 http 段：「url;md5;hash」「a#b」多段、首尾空白；非 URL（csp_X/空）返 null */
    fun jarSpec(raw: String?): String? {
        val s = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        for (seg in s.split('#')) {
            val u = seg.substringBefore(';').trim()
            if (u.startsWith("http://", true) || u.startsWith("https://", true)) return u
        }
        return null
    }

    /** 「;md5;hash」校验值；无标记=不校验 */
    fun jarMd5(raw: String?): String? {
        val s = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        for (seg in s.split('#')) {
            val parts = seg.split(";").map { it.trim() }
            if (parts.size >= 3 && parts[1].equals("md5", true) && parts[2].isNotEmpty()) return parts[2].lowercase()
        }
        return null
    }

    /** csp_X 短名 → catvod 常见包前缀候选，裸名兜底；含 '.' 视为全限定名原样 */
    fun classCandidates(api: String): List<String> {
        val n = api.trim()
        if (n.contains('.')) return listOf(n)
        return listOf("com.github.catvod.spider.$n", "com.catvod.spider.$n", n)
    }

    private val ALIASES = listOf(
        "id" to "vod_id", "name" to "vod_name", "pic" to "vod_pic",
        "remark" to "vod_remarks", "notes" to "vod_remarks", "type" to "type_name",
        "year" to "vod_year", "area" to "vod_area", "actor" to "vod_actor",
        "director" to "vod_director", "content" to "vod_content", "desc" to "vod_content",
        "slug" to "vod_slug",
    )

    /** spider 返回归一：裸数组包成 {list:[…]}；条目缺 vod_* 前缀的别名补齐；playFrom/playUrl 数组形态（catcat）拼回 $$$ 惯例；非法/空 → 空结构 */
    fun normalizeResult(text: String?): JSONObject {
        val v = text?.takeIf { it.isNotBlank() }?.let { runCatching { JSONTokener(it).nextValue() }.getOrNull() }
        val o = when (v) {
            is JSONArray -> JSONObject().put("list", v)
            is JSONObject -> v
            else -> return JSONObject().put("list", JSONArray())
        }
        o.optJSONArray("list")?.let { arr ->
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                for ((from, to) in ALIASES) {
                    if (!item.has(to) && item.has(from)) {
                        val x = item.opt(from)
                        if (x is String || x is Number || x is Boolean) item.put(to, x.toString())
                    }
                }
                patchPlay(item)
            }
        }
        return o
    }

    /** {"playFrom":["线A"],"playUrl":[[{"name":"第1集","url":"x"}]]} → vod_play_from/url（$$$ 线分隔、#集、名$URL） */
    private fun patchPlay(v: JSONObject) {
        if (v.has("vod_play_from") || v.has("playUrl")) return
        val pf = v.optJSONArray("playFrom") ?: return
        val pu = v.optJSONArray("playUrl") ?: return
        if (pf.length() == 0) return
        val flags = ArrayList<String>()
        val groups = ArrayList<String>()
        for (i in 0 until minOf(pf.length(), pu.length())) {
            flags.add(pf.optString(i).ifEmpty { "line${i + 1}" })
            val eps = pu.optJSONArray(i) ?: JSONArray()
            val g = ArrayList<String>()
            for (j in 0 until eps.length()) {
                val e = eps.optJSONObject(j) ?: continue
                val name = e.optString("name")
                val url = e.optString("url")
                if (url.isNotEmpty()) g.add(if (name.isNotEmpty()) name + "${'$'}" + url else url)
            }
            groups.add(g.joinToString("#"))
        }
        v.put("vod_play_from", flags.joinToString("\$\$\$"))
        v.put("vod_play_url", groups.joinToString("\$\$\$"))
    }

    fun md5(bytes: ByteArray): String = digest("MD5", bytes)
    private fun sha1Hex(s: String): String = digest("SHA-1", s.toByteArray())
    private fun digest(alg: String, bytes: ByteArray): String =
        MessageDigest.getInstance(alg).digest(bytes).joinToString("") { "%02x".format(it) }
    private fun md5Hex(f: File): String = runCatching { digest("MD5", f.readBytes()) }.getOrDefault("")

    // ---------- 运行时（装机实测面） ----------

    private var appCtx: Context? = null

    @Synchronized
    fun init(context: Context) { appCtx = context.applicationContext }

    private val instances = ConcurrentHashMap<String, Any>()
    /** 加载失败负缓存（60s）：坏源反复点不触发下载/类查风暴 */
    private val failures = ConcurrentHashMap<String, Long>()
    /** 装载锁按源 key 分段（增长受 MAX_VOD 封顶）：jar 下载是重 I/O，全局锁实测聚合搜索 43 waiters/6s */
    private val loadLocks = ConcurrentHashMap<String, Any>()

    private fun key(s: VodSource) = PerfCore.norm(s.url) + "|" + (s.jar ?: "") + "|" + (s.ext ?: "")

    /** 实例缓存取/装载（同 key 装载互斥由分段锁保证；不同源 jar 下载并行） */
    private fun instance(source: VodSource): Any {
        val k = key(source)
        instances[k]?.let { return it }
        failures[k]?.let { t ->
            if (System.currentTimeMillis() - t < 60_000L) error("spider 近期装载失败：${source.name}")
        }
        val lk = loadLocks.computeIfAbsent(k) { Any() }
        synchronized(lk) {
            instances[k]?.let { return it }
            val inst = try {
                load(source)
            } catch (e: Throwable) {
                failures[k] = System.currentTimeMillis()
                throw e as? Exception ?: RuntimeException(e)
            }
            instances[k] = inst
            failures.remove(k)
            return inst
        }
    }

    private fun load(source: VodSource): Any {
        val ctx = appCtx ?: error("SpiderEngine 未初始化")
        val spec = source.jar?.takeIf { it.isNotBlank() } ?: error("站点缺 jar：${source.name}")
        val path = jarPath(ctx, jarSpec(spec) ?: error("jar 地址无效：$spec"), jarMd5(spec))
        val opt = File(ctx.codeCacheDir, "spider").apply { mkdirs() }
        val loader = DexClassLoader(path, opt.absolutePath, null, SpiderEngine.javaClass.classLoader)
        var last: Throwable? = null
        for (c in classCandidates(source.url)) {
            try {
                val inst = loader.loadClass(c).getDeclaredConstructor().newInstance()
                initSpider(inst, ctx, source.ext)
                return inst
            } catch (e: Throwable) { last = e }
        }
        throw IllegalStateException("spider 类装载失败 ${source.name}：${last?.javaClass?.simpleName}: ${last?.message}")
    }

    /** jar 下载+盘缓存：md5 不符作废重下；落盘后置只读（Android 14+ W^X：可执行 dex 必须只读，否则 SecurityException） */
    private fun jarPath(ctx: Context, url: String, want: String?): String {
        val dir = File(ctx.filesDir, "spiders").apply { mkdirs() }
        val f = File(dir, sha1Hex(url) + ".jar")
        if (f.exists() && f.length() > 0 && (want == null || md5Hex(f) == want)) { protect(f); return f.absolutePath }
        val bytes = runCatching { Http.getBytes(url, timeoutMs = 30000, maxBytes = 128L * 1048576) }
            .getOrElse { throw IllegalStateException("jar 下载失败：${it.message}") }
        if (want != null && md5(bytes) != want) throw IllegalStateException("jar md5 校验不符：$url")
        runCatching { f.delete(); f.writeBytes(bytes) }
            .onFailure { throw IllegalStateException("jar 写盘失败：${it.message}") }
        protect(f)
        return f.absolutePath
    }

    private fun protect(f: File) { runCatching { if (f.canWrite()) f.setReadOnly() } }

    /** catvod Spider 基类两种 init 签名都探；失败不致命（多数 spider 不依赖 ext 初始化） */
    private fun initSpider(inst: Any, ctx: Context, ext: String?) {
        try {
            val m2 = runCatching { inst.javaClass.getMethod("init", Context::class.java, String::class.java) }.getOrNull()
            if (m2 != null) { m2.invoke(inst, ctx, ext ?: ""); return }
            inst.javaClass.getMethod("init", Context::class.java).invoke(inst, ctx)
        } catch (e: Throwable) {
            ErrLog.add("spider", "init ${inst.javaClass.name}: ${e.cause?.message ?: e.message}")
        }
    }

    private val booleanT = java.lang.Boolean.TYPE

    /** 反射按候选签名依次试探；方法全不存在=返 null（上层判空降级），存在但调用抛=异常上抛（记入源错误） */
    private fun invoke(inst: Any, name: String, overloads: List<Pair<Array<Class<*>>, Array<Any?>>>): String? {
        var lastErr: Throwable? = null
        for ((ts, args) in overloads) {
            val m = try { inst.javaClass.getMethod(name, *ts) } catch (e: NoSuchMethodException) { continue }
            val r = try { m.invoke(inst, *args) } catch (e: Throwable) { lastErr = e.cause ?: e; continue }
            return r as? String
        }
        lastErr?.let { throw IllegalStateException("$name() 调用失败：${it.message}") }
        return null
    }

    // ---------- 方法封装（仓库分叉入口） ----------

    suspend fun homeContent(source: VodSource): JSONObject = withContext(Dispatchers.IO) {
        normalizeResult(invoke(instance(source), "homeContent", listOf(arrayOf<Class<*>>(booleanT) to arrayOf<Any?>(false))))
    }

    suspend fun homeVod(source: VodSource): JSONObject = withContext(Dispatchers.IO) {
        normalizeResult(invoke(instance(source), "homeVod", listOf(emptyArray<Class<*>>() to emptyArray())))
    }

    suspend fun category(source: VodSource, tid: String, pg: Int, extend: Map<String, String>): JSONObject =
        withContext(Dispatchers.IO) {
            normalizeResult(
                invoke(
                    instance(source), "categoryContent",
                    listOf(
                        arrayOf<Class<*>>(String::class.java, String::class.java, booleanT, HashMap::class.java) to
                            arrayOf(tid, pg.toString(), false, HashMap(extend)),
                        arrayOf<Class<*>>(String::class.java, String::class.java, booleanT, java.util.Map::class.java) to
                            arrayOf(tid, pg.toString(), false, HashMap(extend)),
                    ),
                )
            )
        }

    suspend fun detail(source: VodSource, id: String): JSONObject = withContext(Dispatchers.IO) {
        normalizeResult(
            invoke(
                instance(source), "detailContent",
                listOf(
                    arrayOf<Class<*>>(List::class.java) to arrayOf<Any?>(listOf(id)),
                    arrayOf<Class<*>>(String::class.java) to arrayOf<Any?>(id),
                ),
            )
        )
    }

    suspend fun search(source: VodSource, wd: String): JSONObject = withContext(Dispatchers.IO) {
        normalizeResult(
            invoke(
                instance(source), "searchContent",
                listOf(
                    arrayOf<Class<*>>(String::class.java, booleanT) to arrayOf<Any?>(wd, false),
                    arrayOf<Class<*>>(String::class.java, booleanT, String::class.java) to arrayOf<Any?>(wd, false, ""),
                ),
            )
        )
    }

    /** 剧集存 id（非 http 直链）时起播解析：返回直链 URL；无 playerContent 或解析失败= null */
    suspend fun playerContent(source: VodSource, flag: String, id: String): String? = withContext(Dispatchers.IO) {
        val text = runCatching {
            invoke(
                instance(source), "playerContent",
                listOf(arrayOf<Class<*>>(String::class.java, String::class.java, List::class.java) to arrayOf<Any?>(flag, id, emptyList<String>())),
            )
        }.getOrNull() ?: return@withContext null
        val t = text.trim()
        if (t.startsWith("http")) return@withContext t
        val o = runCatching { JSONTokener(t).nextValue() as? JSONObject }.getOrNull()
        o?.optString("playUrl")?.takeIf { it.isNotEmpty() }
            ?: o?.optString("url")?.takeIf { it.startsWith("http") }
    }
}
