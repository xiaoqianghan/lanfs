package com.lanfs.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpTest {
    @Test fun ranges() {
        assertEquals(0L..99L, Http.parseRange("bytes=0-99", 1000))
        assertEquals(500L..999L, Http.parseRange("bytes=500-", 1000))
        assertEquals(900L..999L, Http.parseRange("bytes=-100", 1000))
        assertEquals(990L..999L, Http.parseRange("bytes=990-5000", 1000))
        assertEquals(0L..999L, Http.parseRange("bytes=-5000", 1000))
        assertSame(Http.UNSATISFIABLE, Http.parseRange("bytes=1000-", 1000))
        assertSame(Http.UNSATISFIABLE, Http.parseRange("bytes=5-2", 1000))
        assertNull(Http.parseRange(null, 1000))
        assertNull(Http.parseRange("bytes=0-1,5-6", 1000))
        assertNull(Http.parseRange("items=0-1", 1000))
        assertNull(Http.parseRange("bytes=abc-", 1000))
    }

    @Test fun queryDecoding() {
        val q = Http.parseQuery("path=DCIM%2F%E7%9B%B8%E5%86%8C&dl=1&x=a+b&bad=%zz")
        assertEquals("DCIM/相册", q["path"])
        assertEquals("1", q["dl"])
        assertEquals("a b", q["x"])
        assertNull(q["bad"])
    }

    @Test fun encodeRoundTrip() {
        val name = "我的 照片+1&2.jpg"
        assertEquals(name, Http.parseQuery("p=" + Http.encode(name))["p"])
        assertTrue(!Http.encode(name).contains('+'))
    }

    @Test fun contentDispositionHasAsciiFallback() {
        val v = Http.contentDisposition("attachment", "报告\"1\".pdf")
        assertTrue(v, v.startsWith("attachment; filename=\"__"))
        assertTrue(v, v.contains("filename*=UTF-8''%E6%8A%A5%E5%91%8A%221%22.pdf"))
    }

    @Test fun naturalOrder() {
        val sorted = listOf("IMG_10.jpg", "img_2.jpg", "IMG_1.jpg", "b", "A").sortedWith(NaturalOrder)
        assertEquals(listOf("A", "b", "IMG_1.jpg", "img_2.jpg", "IMG_10.jpg"), sorted)
    }

    @Test fun htmlEscape() {
        assertEquals("&lt;b&gt;&amp;&quot;&#39;", HtmlPage.esc("<b>&\"'"))
    }
}
