package com.example.feeder.ai

import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class JsonOutputParserTest {

    @Test
    fun `extracts a plain object`() {
        assertEquals("""{"a":1}""", JsonOutputParser.extractFirstObject("""{"a":1}"""))
    }

    @Test
    fun `extracts from fences and surrounding prose`() {
        assertNotNull(JsonOutputParser.parseObject("```json\n{\"a\":1}\n```"))
        assertNotNull(JsonOutputParser.parseObject("Here you go: {\"a\":1} thanks"))
    }

    @Test
    fun `respects braces inside strings and escaped quotes`() {
        val raw = """{"a":"}","b":"{\"x\":1}","c":{"d":2}}"""
        val parsed = JsonOutputParser.parseObject(raw)
        assertNotNull(parsed)
        assertEquals(2, parsed!!["c"]!!.jsonObject["d"]!!.jsonPrimitive.int)
    }

    @Test
    fun `returns null for empty malformed and oversized input`() {
        assertNull(JsonOutputParser.parseObject(""))
        assertNull(JsonOutputParser.parseObject("no json here"))
        assertNull(JsonOutputParser.parseObject("""{"a":1"""))
        assertNull(
            JsonOutputParser.parseObject(
                "x".repeat(JsonOutputParser.MAX_OUTPUT_CHARS + 1),
            ),
        )
    }

    @Test
    fun `extracts the first object from an array wrapper`() {
        assertEquals(
            """{"a":1}""",
            JsonOutputParser.extractFirstObject("""[{"a":1},{"b":2}]"""),
        )
    }
}
