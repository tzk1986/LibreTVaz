package com.tzk1986.libretvaz.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 方案C 纯逻辑部分（反射/类加载器留给装机实测）：jar 规格解析、类名候选、spider 返回归一 */
class SpiderEngineTest {

    @Test
    fun `jar spec picks first http url from mixed forms`() {
        assertEquals("https://j.com/a.jar", SpiderEngine.jarSpec("https://j.com/a.jar;md5;deadbeef"))
        assertEquals("https://j.com/b.jar", SpiderEngine.jarSpec("https://j.com/b.jar#https://j.com/a.jar"))
        assertEquals("https://j.com/c.jar", SpiderEngine.jarSpec("  https://j.com/c.jar;sha1;abc  "))
        assertNull(SpiderEngine.jarSpec("csp_X"))
        assertNull(SpiderEngine.jarSpec(null))
        assertNull(SpiderEngine.jarSpec(""))
    }

    @Test
    fun `class candidates for short and fqcn`() {
        assertEquals(
            listOf("com.github.catvod.spider.csp_D", "com.catvod.spider.csp_D", "csp_D"),
            SpiderEngine.classCandidates("csp_D"),
        )
        assertEquals(listOf("com.x.csp_Y"), SpiderEngine.classCandidates("com.x.csp_Y"))
    }

    @Test
    fun `bare array result wrapped as list`() {
        val o = SpiderEngine.normalizeResult("""[{"id":"1","name":"片A","pic":"http://p"}]""")
        val v = o.optJSONArray("list").getJSONObject(0)
        assertEquals("1", v.getString("vod_id"))
        assertEquals("片A", v.getString("vod_name"))
        assertEquals("http://p", v.getString("vod_pic"))
    }

    @Test
    fun `object result key-patched and kept`() {
        val o = SpiderEngine.normalizeResult("""{"list":[{"vod_id":"9","vod_name":"B","playUrl":"http://m3u8"}]}""")
        val v = o.optJSONArray("list").getJSONObject(0)
        assertEquals("9", v.getString("vod_id"))
        assertEquals("B", v.getString("vod_name"))
        // playUrl 直链保留原键供后续换线用，不丢
        assertEquals("http://m3u8", v.getString("playUrl"))
    }

    @Test
    fun `class list passthrough`() {
        val o = SpiderEngine.normalizeResult("""{"class":[{"type_id":"1","type_name":"电影"}]}""")
        assertEquals(1, CmsParser.parseTypes(o).size)
    }

    @Test
    fun `invalid json yields empty list object`() {
        val o = SpiderEngine.normalizeResult("not json")
        assertTrue(o.optJSONArray("list") == null || o.optJSONArray("list").length() == 0)
    }

    @Test
    fun `id name alias patch for items missing vod prefix`() {
        val o = SpiderEngine.normalizeResult("""{"list":[{"id":"3","name":"C","remark":"更40","type":"剧","year":"2023","area":"港"}]}""")
        val v = o.optJSONArray("list").getJSONObject(0)
        assertEquals("3", v.getString("vod_id"))
        assertEquals("C", v.getString("vod_name"))
        assertEquals("更40", v.getString("vod_remarks"))
        assertEquals("剧", v.getString("type_name"))
        assertEquals("2023", v.getString("vod_year"))
        assertEquals("港", v.getString("vod_area"))
    }
}
