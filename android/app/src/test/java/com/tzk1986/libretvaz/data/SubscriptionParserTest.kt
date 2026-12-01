package com.tzk1986.libretvaz.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionParserTest {

    @Test
    fun `tvbox tolerates comments and trailing commas`() {
        val text = """
            // 顶部注释
            {
              "name": "我的配置", /* 块注释 */
              "sites": [
                { "name": "A源", "api": "https://a.com/api.php/provide/vod/", "type": 1 },
                { "name": "B源", "api": "https://b.com/api.php/provide/vod", "type": 1 },
              ],
              "lives": [
                { "name": "直播", "type": 0, "url": "https://live.com/m.m3u8", "epg": "https://epg.com" },
              ],
            }
        """.trimIndent()
        val p = SubscriptionParser.parse(text)
        assertEquals("tvbox", p.format)
        assertEquals("我的配置", p.name)
        assertEquals(listOf("https://a.com/api.php/provide/vod", "https://b.com/api.php/provide/vod"), p.vod.map { it.url })
        assertEquals(1, p.live.size)
        assertEquals("https://epg.com", p.live[0].epg)
    }

    // 方案C（用户 2026-12-01 批准）：spider 源改可导入（kind=spider），脚本/URL 形态仍跳过
    @Test
    fun `tvbox imports spider sites and skips script forms`() {
        val text = """{"spider":"https://j.com/all.jar;md5;ab12","sites":[
            {"name":"爬虫","api":"csp_xxx","type":3,"ext":"https://e.com/api"},
            {"name":"jar误写","api":"https://x.com/f.jar","type":3},
            {"name":"脚本","api":"https://x.com/f.js","type":3},
            {"name":"不可搜","api":"https://s.com/api.php/provide/vod","type":1,"searchable":0},
            {"name":"非cms","api":"https://y.com/other","type":4},
            {"name":"cms宽容","api":"https://z.com/api.php/provide/vod/","type":0},
            {"name":"直连","api":"https://w.com/api.php/provide/vod","type":1}
        ]}"""
        val p = SubscriptionParser.parse(text)
        assertEquals(listOf("爬虫", "cms宽容", "直连"), p.vod.map { it.name })
        assertEquals(4, p.skipped)
        assertEquals("spider", p.vod[0].kind)
        assertEquals("csp_xxx", p.vod[0].url)
        assertEquals("https://j.com/all.jar;md5;ab12", p.vod[0].jar)
        assertEquals("https://e.com/api", p.vod[0].ext)
    }

    @Test
    fun `spider jar site override global and object form and fqcn`() {
        val text = """{"spider":{"url":"https://j.com/g.jar"},"sites":[
            {"name":"覆写","api":"csp_a","type":3,"jar":"https://j.com/s.jar;md5;ff"},
            {"name":"全限定","api":"com.github.catvod.spider.B","type":3},
            {"name":"裸串无名","api":"weird","type":3},
            {"name":"裸csp无type","api":"csp_c"}
        ]}"""
        val p = SubscriptionParser.parse(text)
        assertEquals(listOf("覆写", "全限定", "裸csp无type"), p.vod.map { it.name })
        assertEquals(1, p.skipped)
        assertEquals("https://j.com/s.jar;md5;ff", p.vod[0].jar)
        assertEquals("https://j.com/g.jar", p.vod[1].jar)
    }

    @Test
    fun `tvbox live keeps txt and untyped, skips proxy and spider types`() {
        // 与 TVBox 对齐：txt 是合法直播订阅格式；type 仅 proxy://、1(spider) 不可拉取
        val text = """{"lives":[
            {"name":"m3u8","type":0,"url":"https://a.com/x.m3u8"},
            {"name":"txt","type":0,"url":"https://b.com/list.txt"},
            {"name":"无扩展名","url":"https://d.com/playlist"},
            {"name":"proxy","type":0,"url":"proxy://do=live&type=txt"},
            {"name":"其它","type":1,"url":"https://c.com/y.m3u8"}
        ]}"""
        val p = SubscriptionParser.parse(text)
        assertEquals(listOf("m3u8", "txt", "无扩展名", "其它"), p.live.map { it.name })
        assertEquals(1, p.skipped)
    }

    @Test
    fun `no importable source throws`() {
        // 方案C 后纯 spider 配置可导——改脚本站样本验证仍全跳报错
        val text = """{"sites":[{"name":"脚本","api":"https://x.com/f.js","type":3}]}"""
        val e = assertThrows(IllegalArgumentException::class.java) { SubscriptionParser.parse(text) }
        assertTrue(e.message!!.contains("跳过"))
    }

    @Test
    fun `source catalog format uses baseUrl and honors enabled`() {
        val text = """[
            {"name":"X","baseUrl":"https://x.com/api.php/provide/vod/","enabled":true},
            {"name":"Y","baseUrl":"https://y.com/api.php/provide/vod","enabled":false},
            {"name":"Z","baseUrl":"https://x.com/api.php/provide/vod/"}
        ]"""
        val p = SubscriptionParser.parse(text)
        assertEquals("source-catalog", p.format)
        assertEquals(listOf("https://x.com/api.php/provide/vod"), p.vod.map { it.url })
        assertEquals(1, p.skipped)
    }

    @Test
    fun `mixed catalog and url entries throws`() {
        val text = """[{"baseUrl":"https://x.com/api.php/provide/vod"},{"url":"https://y.com/api.php/provide/vod"}]"""
        assertThrows(IllegalArgumentException::class.java) { SubscriptionParser.parse(text) }
    }

    @Test
    fun `bare array parses as libretv source list`() {
        val text = """[
            {"name":"P","url":"https://p.com/api.php/provide/vod/","detail":"https://p.com/?m=vod-detail-id-","isAdult":true},
            {"name":"dup","url":"https://p.com/api.php/provide/vod/"}
        ]"""
        val p = SubscriptionParser.parse(text)
        assertEquals("libretv", p.format)
        assertEquals(1, p.vod.size)
        assertTrue(p.vod[0].isAdult)
        assertEquals("https://p.com/?m=vod-detail-id-", p.vod[0].detail)
    }

    @Test
    fun `object with sources and liveSources`() {
        val text = """{"name":"S","sources":[{"name":"q","url":"http://q.com/api.php/provide/vod"}],
            "liveSources":[{"name":"l","url":"https://l.com/a.m3u8"}]}"""
        val p = SubscriptionParser.parse(text)
        assertEquals("libretv", p.format)
        assertEquals("S", p.name)
        assertEquals(1, p.vod.size)
        assertEquals(1, p.live.size)
    }

    @Test
    fun `invalid json throws`() {
        assertThrows(IllegalArgumentException::class.java) { SubscriptionParser.parse("not json at all {") }
    }

    private val repoA = """{"sites":[{"name":"A1","api":"https://a1.com/api.php/provide/vod","type":1}]}"""
    private val repoB = """{"sites":[{"name":"B1","api":"https://b1.com/api.php/provide/vod","type":1},
        {"name":"Bsp","api":"csp_x","type":3}]}"""
    private val multi = """{"name":"多仓","urls":[
        {"name":"r1","url":"https://repo/a.json"},
        {"name":"r2","url":"https://repo/b.json"},
        {"name":"r3","url":"https://repo/broken.json"}]}"""

    // ===== 方案A（用户 2026-12-01 批准 ABC）：base64 混淆解包 + 每源 headers =====

    private val vodSiteJson = """{"sites":[{"name":"A","api":"https://a.com/api.php/provide/vod","type":1}]}"""

    @Test
    fun `base64 marker prefix unwrapped`() {
        val b64 = java.util.Base64.getEncoder().encodeToString(vodSiteJson.toByteArray())
        val p = SubscriptionParser.parse("base64**$b64")
        assertEquals("tvbox", p.format)
        assertEquals(listOf("A"), p.vod.map { it.name })
    }

    @Test
    fun `base64 double-encoded segments unwrapped`() {
        val enc = java.util.Base64.getEncoder()
        val text = enc.encodeToString("base64".toByteArray()) + "**" + enc.encodeToString(vodSiteJson.toByteArray())
        val p = SubscriptionParser.parse(text)
        assertEquals(listOf("A"), p.vod.map { it.name })
    }

    @Test
    fun `bare base64 blob without marker unwrapped`() {
        val b64 = java.util.Base64.getEncoder().encodeToString(vodSiteJson.toByteArray())
        val p = SubscriptionParser.parse(b64)
        assertEquals(listOf("A"), p.vod.map { it.name })
    }

    @Test
    fun `site headers imported onto source`() {
        val text = """{"sites":[{"name":"H","api":"https://h.com/api.php/provide/vod","type":1,
            "headers":{"User-Agent":"okhttp/4.9.1","Referer":"https://h.com/"}}]}"""
        val p = SubscriptionParser.parse(text)
        assertEquals(mapOf("User-Agent" to "okhttp/4.9.1", "Referer" to "https://h.com/"), p.vod[0].headers)
        assertEquals("json", p.vod[0].kind)
    }

    @Test
    fun `plain json config unaffected by unwrapper`() {
        val p = SubscriptionParser.parse(vodSiteJson)
        assertEquals("tvbox", p.format)
    }

    // ===== 方案B：type=2 XML 接口导入 =====

    @Test
    fun `type2 xml site imported with xml kind`() {
        val text = """{"sites":[
            {"name":"XML源","api":"https://x.com/api.php/provide/vod/at/xml/","type":2},
            {"name":"不可搜","api":"https://y.com/vod.xml","type":2,"searchable":0},
            {"name":"非http","api":"vod.xml","type":2}
        ]}"""
        val p = SubscriptionParser.parse(text)
        assertEquals(listOf("XML源"), p.vod.map { it.name })
        assertEquals("xml", p.vod[0].kind)
        assertEquals("https://x.com/api.php/provide/vod/at/xml", p.vod[0].url)
        assertEquals(2, p.skipped)
    }

    // 装机实测主订阅形态：jar/ext 为「./x」相对引用——按订阅 URL 目录解析（TVBox Json.java 同义）
    @Test
    fun `relative jar and ext resolved against subscription url`() {
        val text = """{"spider":"./HeChengChaXiu.jar","sites":[
            {"name":"熊","api":"csp_XBPQ","type":3,"ext":"./XBPQ/a.json"},
            {"name":"站专","api":"csp_B","type":3,"jar":"./own.jar"}
        ]}"""
        val p = SubscriptionParser.parse(text, baseUrl = "https://sub.com/dir/wmz")
        assertEquals("https://sub.com/dir/HeChengChaXiu.jar", p.vod[0].jar)
        assertEquals("https://sub.com/dir/XBPQ/a.json", p.vod[0].ext)
        assertEquals("https://sub.com/dir/own.jar", p.vod[1].jar)
        // 无来源（粘贴文本）保持原样，不误拼
        val p2 = SubscriptionParser.parse(text)
        assertEquals("./HeChengChaXiu.jar", p2.vod[0].jar)
    }

    @Test
    fun `multi repo expands with partial failure`() {
        val p = runBlocking {
            SubscriptionParser.parseExpanded(multi, fetcher = { url ->
                when (url) {
                    "https://repo/a.json" -> repoA
                    "https://repo/b.json" -> repoB
                    else -> error("404")
                }
            })
        }
        assertEquals("multi-repo", p.format)
        assertEquals("多仓", p.name)
        // 方案C：repoB 的 csp_x 现在可导
        assertEquals(listOf("A1", "B1", "Bsp"), p.vod.map { it.name })
        assertEquals(0, p.skipped)
        assertEquals(3, p.repos)
        assertEquals(1, p.reposFailed)
    }

    @Test
    fun `multi repo dedups across repos`() {
        val m = """{"urls":[{"url":"https://r/1"},{"url":"https://r/2"}]}"""
        val p = runBlocking { SubscriptionParser.parseExpanded(m, fetcher = { repoA }) }
        assertEquals(1, p.vod.size)
    }

    @Test
    fun `multi repo all failing throws`() {
        val e = assertThrows(IllegalArgumentException::class.java) {
            runBlocking { SubscriptionParser.parseExpanded(multi, fetcher = { error("down") }) }
        }
        assertTrue(e.message!!.contains("多仓展开失败"))
    }

    @Test
    fun `tvbox with urls field still parsed as single config`() {
        val text = """{"sites":[{"name":"A","api":"https://a.com/api.php/provide/vod","type":1}],"urls":[]}"""
        val p = runBlocking { SubscriptionParser.parseExpanded(text, fetcher = { error("should not fetch") }) }
        assertEquals("tvbox", p.format)
        assertEquals(0, p.repos)
    }
}
