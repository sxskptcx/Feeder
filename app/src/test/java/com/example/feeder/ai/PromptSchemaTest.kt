package com.example.feeder.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptSchemaTest {

    @Test
    fun `every task has a parseable object schema`() {
        for (task in AiTask.all) {
            val schema = Json.parseToJsonElement(PromptRegistry.jsonSchema(task)).jsonObject
            assertEquals(
                "object",
                (schema["type"] as? JsonPrimitive)?.content,
            )
            val properties = schema["properties"] as? JsonObject
            assertTrue("$task has no properties", properties != null)
            val required = schema["required"] as? JsonArray ?: JsonArray(emptyList())
            for (element in required) {
                val key = element.jsonPrimitive.content
                assertTrue("$task requires unknown $key", properties!!.containsKey(key))
            }
            assertTrue(
                "$task schema does not declare its task field",
                properties!!.containsKey("task"),
            )
        }
    }

    @Test
    fun `schema is valid JSON for every task`() {
        for (task in AiTask.all) {
            val parsed = Json.parseToJsonElement(PromptRegistry.jsonSchema(task))
            assertTrue(parsed.toString().isNotBlank())
        }
    }

    @Test
    fun `system prompt names the task and forbids hidden signals`() {
        for (task in AiTask.all) {
            val system = PromptRegistry.system(task)
            assertTrue(system.contains("Task ${task.id}"))
            assertTrue(system.contains("watchtime", ignoreCase = true))
            assertTrue(system.contains("JSON"))
        }
    }

    @Test
    fun `prompt ids are versioned and unique`() {
        val ids = AiTask.all.map { PromptRegistry.promptId(it) }
        assertEquals(ids.size, ids.distinct().size)
        assertTrue(ids.all { it.version > 0 && it.name.isNotBlank() })
    }
}
