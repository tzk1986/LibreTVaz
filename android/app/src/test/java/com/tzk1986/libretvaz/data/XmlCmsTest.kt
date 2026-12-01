package com.tzk1986.libretvaz.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 方案B：type=2 XML 接口 → Apple JSON 形态转换器（复用 CmsParser 下游） */
class XmlCmsTest {

    @Test
    fun `class ty nodes become type list`() {
        val xml = """<?xml version="1.0"?><rss><class>
            <ty id="1">电影</ty><ty id="2">电视剧</ty>
        </class></rss>"""
        val types = CmsParser.parseTypes(XmlCms.toJson(xml))
        assertEquals(listOf("1" to "电影", "2" to "电视剧"), types.map { it.id to it.name })
    }

    @Test
    fun `list videos mapped with pagecount`() {
        val xml = """<class><ty id="1">电影</ty></class><list page="1" pagecount="8" limit="20" recordcount="150">
            <video><id>10</id><name>A &amp; B</name><type>电影</type><pic>http://p/a.jpg</pic>
            <dt>更新至12集</dt><year>2024</year><area>大陆</area></video></list>"""
        val json = XmlCms.toJson(xml)
        assertEquals("8", json.optString("pagecount"))
        val v = json.optJSONArray("list").getJSONObject(0)
        assertEquals("10", v.getString("vod_id"))
        assertEquals("A & B", v.getString("vod_name"))
        assertEquals("电影", v.getString("type_name"))
        assertEquals("http://p/a.jpg", v.getString("vod_pic"))
        assertEquals("更新至12集", v.getString("vod_remarks"))
        assertEquals("2024", v.getString("vod_year"))
        assertEquals("大陆", v.getString("vod_area"))
    }

    @Test
    fun `parseSearchList consumes converted xml`() {
        val xml = """<list pagecount="2"><video><id>7</id><name>片名</name><pic>http://p.jpg</pic></video></list>"""
        val src = VodSource("x", "http://x.com/vod", kind = VodSource.KIND_XML)
        val list = CmsParser.parseSearchList(XmlCms.toJson(xml), src)
        assertEquals(1, list.size)
        assertEquals("片名", list[0].name)
    }

    @Test
    fun `detail dd groups with name attr become play lines`() {
        val xml = """<video><id>5</id><name>X</name><des>简介</des><dl>
            <dd name="极速">第01集${'$'}http://a/1.m3u8#第02集${'$'}http://a/2.m3u8</dd>
            <dd name="星云">第01集${'$'}http://b/1.m3u8</dd></dl></video>"""
        val src = VodSource("x", "http://x.com/vod", kind = VodSource.KIND_XML)
        val d = CmsParser.parseDetail(XmlCms.toJson(xml), src)
        assertEquals("X", d?.title)
        assertEquals("简介", d?.desc)
        assertEquals(listOf("极速", "星云"), d?.lines?.map { it.flag })
        assertEquals(2, d!!.lines[0].list.size)
        assertEquals("http://a/2.m3u8", d.lines[0].list[1].link)
    }

    @Test
    fun `inline flag markers split dd body`() {
        val xml = """<video><id>6</id><name>Y</name><dl><dd>&gt;&gt;A线&lt;&lt;第01集${'$'}http://a/1.m3u8&gt;&gt;B线&lt;&lt;第01集${'$'}http://b/1.m3u8</dd></dl></video>"""
        val src = VodSource("x", "http://x.com/vod", kind = VodSource.KIND_XML)
        val d = CmsParser.parseDetail(XmlCms.toJson(xml), src)
        assertEquals(listOf("A线", "B线"), d?.lines?.map { it.flag })
    }

    @Test
    fun `cdata and entities decoded`() {
        val xml = """<list><video><id>1</id><name><![CDATA[一拳 & 超人]]></name></video></list>"""
        val v = XmlCms.toJson(xml).optJSONArray("list").getJSONObject(0)
        assertEquals("一拳 & 超人", v.getString("vod_name"))
    }

    @Test
    fun `garbage xml yields empty structures`() {
        val json = XmlCms.toJson("not xml at all")
        assertTrue(json.optJSONArray("list") == null || json.optJSONArray("list").length() == 0)
        assertTrue(CmsParser.parseTypes(json).isEmpty())
    }

    @Test
    fun `ty with id attr only and empty video list`() {
        val json = XmlCms.toJson("""<class><ty id="9">综艺</ty></class><list></list>""")
        assertEquals(1, CmsParser.parseTypes(json).size)
        assertEquals(0, json.optJSONArray("list")?.length() ?: 0)
    }
}
