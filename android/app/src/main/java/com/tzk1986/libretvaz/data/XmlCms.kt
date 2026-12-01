package com.tzk1986.libretvaz.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * 方案B（用户 2026-12-01 批准）：TVBox type=2 XML 接口 → Apple CMS JSON 形态转换器。
 * 移植 TVBox XmlParse 的映射语义（class/ty、list/video、dl/dd、>>flag<< 内联线路），
 * 产出直接喂 CmsParser.parseTypes/parseSearchList/parseDetail，下游零改动。
 */
internal object XmlCms {
    private val VIDEO = Regex("(?is)<video\\b[^>]*>(.*?)</video>")
    private val CLASS_BLOCK = Regex("(?is)<class\\b[^>]*>(.*?)</class>")
    private val TY = Regex("(?is)<(ty|category)\\b([^>]*)>(.*?)</(?:ty|category)>")
    private val LIST_TAG = Regex("(?is)<list\\b([^>]*)>")
    private val DL = Regex("(?is)<dl\\b[^>]*>(.*?)</dl>")
    private val DD = Regex("(?is)<(dd|ur)\\b([^>]*)>(.*?)</(?:dd|ur)>")
    private val DD_SELF = Regex("(?is)<(dd|ur)\\b([^>]*)/>")
    private val INLINE_FLAG = Regex("(?s)>>([^<>]*?)<<")
    private val FIELD = Regex("(?is)<([a-zA-Z_]\\w*)\\b[^>]*>(.*?)</\\1>")
    private val CDATA = Regex("(?is)<!\\[CDATA\\[(.*?)]]>")
    private val ENT = Regex("&(#x[0-9a-fA-F]+|#\\d+|amp|lt|gt|quot|apos);")
    private val ENT_MAP = mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'")

    fun toJson(xml: String): JSONObject {
        val root = JSONObject()
        val classes = JSONArray()
        CLASS_BLOCK.find(xml)?.let { block ->
            for (m in TY.findAll(block.groupValues[1])) {
                val id = attr(m.groupValues[2], "id").orEmpty()
                val name = decode(inner(m.groupValues[3]))
                if (id.isNotEmpty() && name.isNotEmpty()) {
                    classes.put(JSONObject().put("type_id", id).put("type_name", name))
                }
            }
        }
        if (classes.length() > 0) root.put("class", classes)

        LIST_TAG.find(xml)?.groupValues?.get(1)?.let { a ->
            attr(a, "pagecount")?.let { root.put("pagecount", it) }
            attr(a, "recordcount")?.let { root.put("total", it) }
        }
        val list = JSONArray()
        for (v in VIDEO.findAll(xml)) {
            val body = v.groupValues[1]
            val o = JSONObject()
            for (f in FIELD.findAll(body)) {
                val key = f.groupValues[1].lowercase()
                val val0 = decode(inner(f.groupValues[2]))
                if (val0.isEmpty()) continue
                when (key) {
                    "id" -> o.put("vod_id", val0)
                    "name" -> o.put("vod_name", val0)
                    "type" -> { o.put("type_name", val0); o.put("vod_type", val0) }
                    "pic" -> o.put("vod_pic", val0)
                    "dt", "remarks", "note" -> o.put("vod_remarks", val0)
                    "year" -> o.put("vod_year", val0)
                    "area" -> o.put("vod_area", val0)
                    "actor" -> o.put("vod_actor", val0)
                    "director" -> o.put("vod_director", val0)
                    "des", "content", "brief" -> o.put("vod_content", val0)
                }
            }
            DL.find(body)?.groupValues?.get(1)?.let { dl -> parseDl(dl, o) }
            list.put(o)
        }
        root.put("list", list)
        return root
    }

    /** dd 组 → vod_play_from/vod_play_url（$$$ 线分隔、# 集分隔、名$URL） */
    private fun parseDl(dl: String, o: JSONObject) {
        val flags = ArrayList<String>()
        val groups = ArrayList<String>()
        for (m in DD.findAll(dl)) {
            collectGroup(attr(m.groupValues[2], "name") ?: attr(m.groupValues[2], "flag"), m.groupValues[3], flags, groups)
        }
        if (groups.isEmpty()) for (m in DD_SELF.findAll(dl)) {
            collectGroup(attr(m.groupValues[2], "name") ?: attr(m.groupValues[2], "flag"), "", flags, groups)
        }
        if (flags.isEmpty()) return
        o.put("vod_play_from", flags.joinToString("\$\$\$"))
        o.put("vod_play_url", groups.joinToString("\$\$\$"))
    }

    /** 单个 dd：优先按 >>flag<< 内联切线，否则整体一条线 */
    private fun collectGroup(named: String?, text: String, flags: MutableList<String>, groups: MutableList<String>) {
        val body = decode(inner(text))
        if (named.isNullOrEmpty()) {
            val marks = INLINE_FLAG.findAll(body).toList()
            if (marks.none()) {
                if (body.isNotBlank()) { flags.add("default"); groups.add(episodes(body)) }
                return
            }
            marks.forEachIndexed { i, mk ->
                val from = mk.range.last + 1
                val to = if (i + 1 < marks.size) marks[i + 1].range.first else body.length
                val ep = body.substring(minOf(from, body.length), minOf(to, body.length))
                flags.add(mk.groupValues[1].ifBlank { "line${i + 1}" })
                groups.add(episodes(ep))
            }
        } else {
            flags.add(named)
            groups.add(episodes(body))
        }
    }

    private fun episodes(body: String): String =
        body.split('#', '\n').map { it.trim() }.filter { it.isNotEmpty() && it.contains('$') }.joinToString("#")

    /** 取 CDATA 包裹内容或原文 */
    private fun inner(s: String): String {
        val t = s.trim()
        CDATA.matchEntire(t)?.let { return it.groupValues[1] }
        return t
    }

    private fun decode(s: String): String = ENT.replace(s) { m ->
        val g = m.groupValues[1]
        ENT_MAP[g] ?: when {
            g.startsWith("&#x") -> g.drop(3).toIntOrNull(16)?.let { String(Character.toChars(it)) } ?: m.value
            g.startsWith("#") -> g.drop(1).toIntOrNull()?.let { String(Character.toChars(it)) } ?: m.value
            else -> m.value
        }
    }

    private fun attr(attrs: String, name: String): String? {
        val m = Regex("(?is)\\b${Regex.escape(name)}\\s*=\\s*\"([^\"]*)\"|\\b${Regex.escape(name)}\\s*=\\s*'([^']*)'").find(attrs)
            ?: return null
        return (m.groupValues[1].ifEmpty { m.groupValues[2] }).trim().ifEmpty { null }
    }
}
