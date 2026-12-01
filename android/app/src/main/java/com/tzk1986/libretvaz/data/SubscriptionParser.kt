package com.tzk1986.libretvaz.data

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.regex.Pattern

/**
 * 订阅配置解析（移植自 Web 端 tvbox-parser.ts / source-list.ts）：
 * 自动识别 TVBOX 配置 / LibreTV-SourceList / 接口目录三种格式，容错注释与尾随逗号。
 */
data class ParsedSubscription(
    val name: String?,
    val vod: List<VodSource>,
    val live: List<LiveSource>,
    val skipped: Int,
    val format: String,
    /** 多仓展开时的仓库总数与失败数；非多仓为 0 */
    val repos: Int = 0,
    val reposFailed: Int = 0,
)

object SubscriptionParser {
    private const val MAX_VOD = 200
    private const val MAX_LIVE = 50
    private const val MAX_REPOS = 20
    private val CSP_NAME = Pattern.compile("^csp_", Pattern.CASE_INSENSITIVE)
    private val SCRIPT_EXT = Pattern.compile("\\.(?:js|py)(?:[?#].*)?$", Pattern.CASE_INSENSITIVE)
    private val JAR_EXT = Pattern.compile("\\.jar(?:[?#].*)?$", Pattern.CASE_INSENSITIVE)
    private val CMS_API_PATTERN =
        Pattern.compile("/api\\.php/provide/vod(?![^?#]*/at/xml)(?:[/?#]|$)", Pattern.CASE_INSENSITIVE)
    private val PROXY_URL = Pattern.compile("^proxy://", Pattern.CASE_INSENSITIVE)
    private val HTTP_PREFIX = Pattern.compile("^https?://", Pattern.CASE_INSENSITIVE)

    /** baseUrl=订阅来源 URL：TVBox 语义解析「./x.jar」「./x.json」相对引用（拼订阅目录），粘贴文本无来源传 "" */
    fun parse(text: String, baseUrl: String = ""): ParsedSubscription = parseRoot(rootOf(text), baseUrl)

    /** TVBox Json.java 同义：jar/ext 不以 http 也不以 '/' 起头 = 订阅地址目录相对拼接；'/'=宿主本地路径原样；对象型内联配置不处理 */
    private fun resolveRel(raw: String?, base: String): String? {
        val j = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (j.startsWith("/") || HTTP_PREFIX.matcher(j).find()) return j
        val dir = base.substringBeforeLast('/', "")
        return if (dir.isNotEmpty() && HTTP_PREFIX.matcher(dir).find()) dir + "/" + j.removePrefix("./") else j
    }

    private fun rootOf(text: String): Any {
        val raw = text.removePrefix("﻿")
        jsonStruct(raw)?.let { return it }
        // 直解不出 JSON 结构才进混淆解包（避免把「// 注释 + JSON」误当 base64 吞掉）
        var s = raw.trim()
        repeat(3) {
            s = unwrapLayer(s) ?: throw IllegalArgumentException("订阅内容不是合法的 JSON")
            jsonStruct(s)?.let { return it }
        }
        throw IllegalArgumentException("订阅内容不是合法的 JSON")
    }

    /** JSONTokener 对裸 token 也宽容返回字符串（如「base64**…」首段），须限定结构体才算解出；先去注释再判头（支持前置注释的 JSON） */
    private fun jsonStruct(t: String): Any? = runCatching {
        val cleaned = sanitizeJson(t)
        val trimmed = cleaned.trimStart()
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return@runCatching null
        JSONTokener(cleaned).nextValue().takeIf { it is JSONObject || it is JSONArray }
    }.getOrNull()

    // 一层解包：优先剥 base64 双星标记与尾段，其次整体 b64；解出非空文本才继续（嵌套混淆靠循环）
    private fun unwrapLayer(s: String): String? {
        val candidates = ArrayList<String>()
        Regex("^base64\\*\\*", RegexOption.IGNORE_CASE).find(s)?.let { candidates.add(s.removeRange(it.range)) }
        if (s.contains("**")) candidates.add(s.substringAfterLast("**"))
        candidates.add(s)
        for (c in candidates) {
            val d = runCatching { String(java.util.Base64.getMimeDecoder().decode(c), Charsets.UTF_8).trim() }
                .getOrNull()
            if (d != null && d.isNotBlank() && d != s) return d
        }
        return null
    }

    /** site.headers JSON 对象 → 扁平 map（值非基本类型的键丢弃） */
    private fun parseHeaders(v: Any?): Map<String, String> {
        val o = v as? JSONObject ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (k in o.keys()) {
            val x = o.opt(k)
            if (x is String || x is Number || x is Boolean) out[k] = x.toString()
        }
        return out
    }

    private fun parseRoot(root: Any, baseUrl: String): ParsedSubscription = when {
        root is JSONObject && (root.optJSONArray("sites") != null || root.optJSONArray("lives") != null) ->
            parseTvbox(root, baseUrl)
        root is JSONArray && root.length() > 0 && allCatalogEntries(root) -> parseCatalog(root)
        root is JSONArray && root.length() > 0 && someCatalogEntries(root) ->
            throw IllegalArgumentException("混用了 baseUrl 与 url 两种条目，请统一格式")
        else -> parseSourceList(root)
    }

    /** 多仓配置：顶层含 urls 数组且无 sites（影视仓/TVBox 多仓首页） */
    private fun isMultiRepo(root: Any): Boolean =
        root is JSONObject && root.optJSONArray("sites") == null && root.optJSONArray("urls") != null

    /**
     * 多仓展开导入：并行拉取各仓库配置（上限 MAX_REPOS）并逐个解析合并。
     * 单仓失败不影响其余仓库；全部失败时抛异常。fetcher 由调用方提供（网络实现留在 Store 层）。
     */
    suspend fun parseExpanded(
        text: String,
        fetcher: suspend (url: String) -> String,
        baseUrl: String = "",
    ): ParsedSubscription {
        val root = rootOf(text)
        if (!isMultiRepo(root)) return parseRoot(root, baseUrl)
        val arr = (root as JSONObject).optJSONArray("urls")!!
        val entries = (0 until arr.length())
            .mapNotNull { arr.optJSONObject(it) }
            .filter { it.opt("enabled") != false }
            .take(MAX_REPOS)
        val results = coroutineScope {
            entries.map { entry ->
                async {
                    runCatching {
                        val url = normalizeUrl(entry.opt("url"), false)
                            ?: error("仓库地址无效")
                        parse(fetcher(url), baseUrl = url) // 仓库配置内相对 jar/ext 按仓库地址解析
                    }
                }
            }.awaitAll()
        }
        val vod = ArrayList<VodSource>()
        val live = ArrayList<LiveSource>()
        var skipped = 0
        var failed = 0
        for (r in results) {
            val parsed = r.getOrNull()
            if (parsed == null) { failed++; continue }
            for (s in parsed.vod) if (vod.size < MAX_VOD && vod.none { it.url == s.url }) vod.add(s)
            for (s in parsed.live) if (live.size < MAX_LIVE && live.none { it.url == s.url }) live.add(s)
            skipped += parsed.skipped
        }
        if (vod.isEmpty() && live.isEmpty()) {
            throw IllegalArgumentException("多仓展开失败：${failed}/${entries.size} 个仓库均不可用或无可导入源")
        }
        return ParsedSubscription(
            name = optionalString(root.opt("name")),
            vod = vod, live = live, skipped = skipped,
            format = "multi-repo", repos = entries.size, reposFailed = failed,
        )
    }

    /** 剥离字符串外的行注释与块注释、删除尾随逗号、转义字符串内裸控制字符 */
    private fun sanitizeJson(input: String): String {
        val stripped = stripCommentsAndFixControl(input)
        return stripTrailingCommas(stripped)
    }

    private fun stripCommentsAndFixControl(text: String): String {
        val out = StringBuilder(text.length)
        var inString = false
        var inLine = false
        var inBlock = false
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            val next = if (i + 1 < text.length) text[i + 1] else ' '
            when {
                inLine -> {
                    if (ch == '\n') { inLine = false; out.append(ch) }
                }
                inBlock -> if (ch == '*' && next == '/') { inBlock = false; i++ }
                inString -> {
                    if (ch == '\\') { out.append(ch).append(next); i++ }
                    else if (ch == '"') { inString = false; out.append(ch) }
                    else if (ch.code < 0x20) {
                        when (ch) {
                            '\n' -> out.append("\\n")
                            '\r' -> out.append("\\r")
                            '\t' -> out.append("\\t")
                            else -> out.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                        }
                    } else out.append(ch)
                }
                else -> when {
                    ch == '"' -> { inString = true; out.append(ch) }
                    ch == '/' && next == '/' -> { inLine = true; i++ }
                    ch == '/' && next == '*' -> { inBlock = true; i++ }
                    else -> out.append(ch)
                }
            }
            i++
        }
        return out.toString()
    }

    private fun stripTrailingCommas(text: String): String {
        val out = StringBuilder(text.length)
        var inString = false
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (inString) {
                out.append(ch)
                if (ch == '\\' && i + 1 < text.length) { out.append(text[i + 1]); i++ }
                else if (ch == '"') inString = false
            } else if (ch == '"') {
                inString = true; out.append(ch)
            } else if (ch == ',') {
                var j = i + 1
                while (j < text.length && text[j].isWhitespace()) j++
                if (j < text.length && (text[j] == '}' || text[j] == ']')) { /* 丢尾逗号 */ }
                else out.append(ch)
            } else out.append(ch)
            i++
        }
        return out.toString()
    }

    private fun normalizeUrl(raw: Any?, trimTrailingSlash: Boolean): String? {
        val trimmed = (raw as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (!HTTP_PREFIX.matcher(trimmed).find()) return null
        var u = trimmed.replace(Regex("[?#]+$"), "")
        if (trimTrailingSlash) u = u.replace(Regex("/+$"), "")
        return u.takeIf { it.isNotEmpty() }
    }

    private fun optionalString(raw: Any?): String? =
        (raw as? String)?.trim()?.takeIf { it.isNotEmpty() }

    private fun toNumber(raw: Any?): Int? = when (raw) {
        is Int -> raw
        is Long -> raw.toInt()
        is Double -> raw.toInt()
        is String -> raw.trim().toIntOrNull()
        else -> null
    }

    private fun allCatalogEntries(arr: JSONArray): Boolean =
        (0 until arr.length()).all { (arr.opt(it) as? JSONObject)?.has("baseUrl") == true }

    private fun someCatalogEntries(arr: JSONArray): Boolean =
        (0 until arr.length()).any { (arr.opt(it) as? JSONObject)?.has("baseUrl") == true }

    private class Skips { var count = 0 }

    private fun parseTvbox(root: JSONObject, baseUrl: String): ParsedSubscription {
        val skips = Skips()
        val vod = collectSites(root.optJSONArray("sites") ?: JSONArray(), skips, globalJar(root, baseUrl), baseUrl)
        val live = collectLives(root.optJSONArray("lives") ?: JSONArray(), skips)
        if (vod.isEmpty() && live.isEmpty()) {
            throw IllegalArgumentException(
                if (skips.count > 0) "配置中没有可直接导入的源：已跳过 ${skips.count} 个条目（多为脚本/代理/无效形态）"
                else "配置中没有可用的站点（sites / lives 均为空）"
            )
        }
        return ParsedSubscription(optionalString(root.opt("name")), vod, live, skips.count, "tvbox")
    }

    /** 全局 spider 字段：字符串直存或 {"url":…} 对象（TVBox 两种写法都见）；相对形态拼订阅目录 */
    private fun globalJar(root: JSONObject, baseUrl: String): String? = resolveJar(when (val v = root.opt("spider")) {
        is String -> v.trim().takeIf { it.isNotEmpty() }
        is JSONObject -> optionalString(v.opt("url"))
        else -> null
    }, baseUrl)

    /** jar 相对解析：仅 http 可下载的形态提升为绝对 URL；assets://等本地形态原样（引擎判非 http 报错） */
    private fun resolveJar(raw: String?, base: String): String? {
        val r = resolveRel(raw, base) ?: return null
        return if (HTTP_PREFIX.matcher(r).find()) r else raw
    }

    /** site.ext 原文（字符串/JSON 对象都转文本交给 spider init）；字符串相对形态拼订阅目录 */
    private fun extOf(site: JSONObject, baseUrl: String): String? = when (val v = site.opt("ext")) {
        is String -> resolveRel(v.trim().takeIf { it.isNotEmpty() }, baseUrl)
        is JSONObject -> v.toString()
        else -> null
    }

    private fun collectSites(sites: JSONArray, skips: Skips, globalJar: String?, baseUrl: String): List<VodSource> {
        val seen = HashSet<String>()
        val out = ArrayList<VodSource>()
        for (i in 0 until sites.length()) {
            val site = sites.optJSONObject(i) ?: continue
            val name = optionalString(site.opt("name"))
            val api = optionalString(site.opt("api"))
            val type = toNumber(site.opt("type"))
            if (api == null) { skips.count++; continue }
            if (site.opt("searchable") == 0 || site.opt("searchable") == "0") { skips.count++; continue }
            // 方案C（用户 2026-12-01 批准）：type=3 / csp_ 短名 = spider 源，类名有效即导入；
            // jar=站点自带 ?: 全局 spider；js/py 脚本与 api 误写为 URL 的仍跳过（运行时加载不了）
            if (type == 3 || CSP_NAME.matcher(api).find()) {
                if (HTTP_PREFIX.matcher(api).find() || SCRIPT_EXT.matcher(api).find() ||
                    !CSP_NAME.matcher(api).find() && !api.contains('.')
                ) { skips.count++; continue }
                val jar = resolveJar(optionalString(site.opt("jar")), baseUrl) ?: globalJar
                if (!seen.add("spider:$api:$jar")) continue
                if (out.size >= MAX_VOD) break
                out.add(
                    VodSource(
                        name ?: api, api,
                        kind = VodSource.KIND_SPIDER,
                        headers = parseHeaders(site.opt("headers")),
                        ext = extOf(site, baseUrl),
                        jar = jar,
                    ),
                )
                continue
            }
            if (SCRIPT_EXT.matcher(api).find() || JAR_EXT.matcher(api).find()) { skips.count++; continue }
            if (!HTTP_PREFIX.matcher(api).find()) { skips.count++; continue }
            // 方案B：type=2 XML 接口直收（转换器 XmlCms 归一后走同一条解析链）
            val importable = type == 1 || type == 2 ||
                (type == null || type == 0 || type == 4) && CMS_API_PATTERN.matcher(api).find()
            if (!importable) { skips.count++; continue }
            val url = normalizeUrl(api, true) ?: run { skips.count++; continue }
            if (!seen.add(url)) continue
            if (out.size >= MAX_VOD) break
            out.add(
                VodSource(
                    name ?: hostnameOf(url), url,
                    kind = if (type == 2) VodSource.KIND_XML else VodSource.KIND_JSON,
                    headers = parseHeaders(site.opt("headers")),
                ),
            )
        }
        return out
    }

    private fun collectLives(lives: JSONArray, skips: Skips): List<LiveSource> {
        val seen = HashSet<String>()
        val out = ArrayList<LiveSource>()
        for (i in 0 until lives.length()) {
            val live = lives.optJSONObject(i) ?: continue
            val name = optionalString(live.opt("name"))
            val url = normalizeUrl(live.opt("url"), false) ?: run { skips.count++; continue }
            // 与 TVBox 对齐：不按 type/扩展名过滤，运行时按内容识别 m3u/txt/json；
            // 仅剔除无 http 拉取语义的 proxy:// 内嵌条目
            if (PROXY_URL.matcher(url).find()) {
                skips.count++; continue
            }
            if (!seen.add(url)) continue
            if (out.size >= MAX_LIVE) break
            out.add(LiveSource(name ?: hostnameOf(url), url, normalizeUrl(live.opt("epg"), false)))
        }
        return out
    }

    private fun parseCatalog(arr: JSONArray): ParsedSubscription {
        val seen = HashSet<String>()
        val vod = ArrayList<VodSource>()
        var skipped = 0
        for (i in 0 until arr.length()) {
            val entry = arr.optJSONObject(i) ?: continue
            if (entry.opt("enabled") == false) { skipped++; continue }
            val url = normalizeUrl(entry.opt("baseUrl"), true) ?: run { skipped++; continue }
            if (!seen.add(url)) continue
            if (vod.size >= MAX_VOD) break
            vod.add(VodSource(optionalString(entry.opt("name")) ?: hostnameOf(url), url))
        }
        if (vod.isEmpty()) throw IllegalArgumentException("接口目录中没有启用且可用的 baseUrl 条目")
        return ParsedSubscription(null, vod, emptyList(), skipped, "source-catalog")
    }

    private fun parseSourceList(root: Any?): ParsedSubscription {
        val asArray = root as? JSONArray
        val obj = if (asArray != null) null else root as? JSONObject
        val rawVod = asArray ?: obj?.optJSONArray("sources") ?: JSONArray()
        val rawLive = obj?.optJSONArray("liveSources") ?: JSONArray()
        if (rawVod.length() == 0 && rawLive.length() == 0) {
            throw IllegalArgumentException("订阅内容格式不正确（缺少 sources / liveSources 数组）")
        }
        val vodSeen = HashSet<String>()
        val vod = ArrayList<VodSource>()
        for (i in 0 until rawVod.length()) {
            if (vod.size >= MAX_VOD) break
            val s = rawVod.optJSONObject(i) ?: continue
            val url = normalizeUrl(s.opt("url"), true) ?: continue
            if (!vodSeen.add(url)) continue
            vod.add(
                VodSource(
                    name = optionalString(s.opt("name")) ?: hostnameOf(url),
                    url = url,
                    detail = normalizeUrl(s.opt("detail"), false),
                    isAdult = s.opt("isAdult") == true,
                )
            )
        }
        val liveSeen = HashSet<String>()
        val live = ArrayList<LiveSource>()
        for (i in 0 until rawLive.length()) {
            if (live.size >= MAX_LIVE) break
            val s = rawLive.optJSONObject(i) ?: continue
            val url = normalizeUrl(s.opt("url"), false) ?: continue
            if (!liveSeen.add(url)) continue
            live.add(LiveSource(optionalString(s.opt("name")) ?: hostnameOf(url), url, normalizeUrl(s.opt("epg"), false)))
        }
        return ParsedSubscription(obj?.let { optionalString(it.opt("name")) }, vod, live, 0, "libretv")
    }

    private fun hostnameOf(url: String): String =
        url.substringAfter("://").substringBefore('/').substringBefore(':')
}
