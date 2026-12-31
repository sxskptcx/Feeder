package com.example.feeder.feed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RangeRequestPolicyTest {

    @Test
    fun `googlevideo hosts and rqh urls need bounded ranges`() {
        assertTrue(
            RangeRequestPolicy.requiresBoundedRange(
                "rr3---sn-a5meknsy.googlevideo.com",
                "itag=137&rqh=1",
            ),
        )
        assertTrue(RangeRequestPolicy.requiresBoundedRange("GOOGLEVIDEO.COM", null))
        assertTrue(RangeRequestPolicy.requiresBoundedRange("yt.chocolatemoo53.com", "a=1&rqh=1&b=2"))
        assertTrue(RangeRequestPolicy.requiresBoundedRange("cdn.example.com", "Rqh=1"))
        assertFalse(RangeRequestPolicy.requiresBoundedRange("cdn.example.com", "rqh=0"))
        assertFalse(RangeRequestPolicy.requiresBoundedRange("cdn.example.com", "arqh=1"))
        assertFalse(RangeRequestPolicy.requiresBoundedRange("cdn.example.com", null))
        assertFalse(RangeRequestPolicy.requiresBoundedRange("video.twimg.com", "tag=1"))
        assertFalse(RangeRequestPolicy.requiresBoundedRange("notgooglevideo.com", ""))
    }

    @Test
    fun `full file probe targets the last declared byte`() {
        assertEquals(
            "37499140-37499140",
            RangeRequestPolicy.fullFileProbeRange("itag=136&clen=37499141&dur=514.0"),
        )
        assertEquals(
            "99-99",
            RangeRequestPolicy.fullFileProbeRange("foo=1&CLEN=100"),
        )
    }

    @Test
    fun `full file probe ignores missing or unusable lengths`() {
        assertNull(RangeRequestPolicy.fullFileProbeRange(null))
        assertNull(RangeRequestPolicy.fullFileProbeRange(""))
        assertNull(RangeRequestPolicy.fullFileProbeRange("itag=136"))
        assertNull(RangeRequestPolicy.fullFileProbeRange("clen="))
        assertNull(RangeRequestPolicy.fullFileProbeRange("clen=abc"))
        assertNull(RangeRequestPolicy.fullFileProbeRange("clen=0"))
        assertNull(RangeRequestPolicy.fullFileProbeRange("clen=1"))
    }

    @Test
    fun `chunk length respects unknown remaining and caps at chunk size`() {
        assertEquals(256L * 1024, RangeRequestPolicy.chunkLength(-1L))
        assertEquals(256L * 1024, RangeRequestPolicy.chunkLength(Long.MAX_VALUE))
        assertEquals(1234L, RangeRequestPolicy.chunkLength(1234L))
        assertEquals(0L, RangeRequestPolicy.chunkLength(0L))
        assertEquals(512L, RangeRequestPolicy.chunkLength(12345L, chunkBytes = 512L))
        assertEquals(1L, RangeRequestPolicy.chunkLength(-1L, chunkBytes = 0L))
    }

    @Test
    fun `end exclusive saturates instead of overflowing`() {
        assertEquals(100L, RangeRequestPolicy.endExclusive(40L, 60L))
        assertEquals(Long.MAX_VALUE, RangeRequestPolicy.endExclusive(0L, -1L))
        assertEquals(Long.MAX_VALUE, RangeRequestPolicy.endExclusive(Long.MAX_VALUE - 5L, 10L))
    }

    @Test
    fun `parses valid content range headers`() {
        assertEquals(
            RangeRequestPolicy.ContentRange(0L, 1048575L, 33026567L),
            RangeRequestPolicy.parseContentRange("bytes 0-1048575/33026567"),
        )
        assertEquals(
            RangeRequestPolicy.ContentRange(100L, 199L, total = null),
            RangeRequestPolicy.parseContentRange(" BYTES 100-199/* "),
        )
        assertEquals(100L, RangeRequestPolicy.parseContentRange("bytes 0-99/100")?.length)
    }

    @Test
    fun `rejects malformed or inverted content ranges`() {
        assertNull(RangeRequestPolicy.parseContentRange(null))
        assertNull(RangeRequestPolicy.parseContentRange("bytes */100"))
        assertNull(RangeRequestPolicy.parseContentRange("bytes 10-5/100"))
        assertNull(RangeRequestPolicy.parseContentRange("bytes 0-10"))
        assertNull(RangeRequestPolicy.parseContentRange("items 0-10/100"))
    }
}
