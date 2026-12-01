package com.tzk1986.libretvaz.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 点播源持久化编解码（方案A/B/C 扩字段后必须跨会话存活；旧 JSON 缺字段回落默认值） */
class VodSourceCodecTest {

    @Test
    fun `roundtrip keeps new fields`() {
        val list = listOf(
            VodSource(
                name = "X", url = "https://x.com/api.php/provide/vod",
                kind = "xml", headers = mapOf("User-Agent" to "ua/1", "Referer" to "https://x.com/"),
                ext = "{\"a\":1}", jar = "https://y.com/s.jar",
            ),
            VodSource(name = "Y", url = "https://y.com/api.php/provide/vod"),
        )
        val back = VodSourceCodec.decode(VodSourceCodec.encode(list))
        assertEquals(list, back)
    }

    @Test
    fun `defaults not written to json`() {
        val json = VodSourceCodec.encode(listOf(VodSource("Y", "https://y.com/api.php/provide/vod")))
        assertTrue(!json.contains("kind") && !json.contains("headers") && !json.contains("jar") && !json.contains("ext"))
    }

    @Test
    fun `legacy json decodes to json kind defaults`() {
        val back = VodSourceCodec.decode("""[{"name":"L","url":"https://l.com/vod","isAdult":true}]""")
        assertEquals("json", back[0].kind)
        assertTrue(back[0].headers.isEmpty())
        assertTrue(back[0].isAdult)
    }
}
