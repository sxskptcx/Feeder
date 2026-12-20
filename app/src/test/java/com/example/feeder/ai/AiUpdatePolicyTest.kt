package com.example.feeder.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AiUpdatePolicyTest {

    @Test
    fun implausibleTopicsAndCategoriesAreDropped() {
        assertTrue(AiUpdatePolicy.isPlausibleCategory("Documentaries"))
        assertTrue(!AiUpdatePolicy.isPlausibleCategory("  "))
        assertTrue(!AiUpdatePolicy.isPlausibleCategory("x".repeat(41)))
        assertTrue(!AiUpdatePolicy.isPlausibleCategory("u/Someone"))
        assertTrue(!AiUpdatePolicy.isPlausibleCategory("https://example.com"))
        assertTrue(AiUpdatePolicy.isPlausibleTopic("rain world"))
        assertTrue(!AiUpdatePolicy.isPlausibleTopic("group"))
        assertTrue(!AiUpdatePolicy.isPlausibleTopic(""))
    }

    @Test
    fun repairHintsAreConcrete() {
        assertTrue(
            AiUpdatePolicy.repairHint(
                AiTask.MenuRebuild,
                "baseGeneration must be a non-negative number",
                7,
            ).contains("bare number 7"),
        )
        assertTrue(
            AiUpdatePolicy.repairHint(AiTask.RandomQueries, "missing task", null)
                .contains("random_queries"),
        )
        assertTrue(
            AiUpdatePolicy.repairHint(AiTask.MenuRebuild, "not a JSON object", null)
                .contains("one JSON object"),
        )
        assertTrue(
            AiUpdatePolicy.repairHint(
                AiTask.RandomQueries,
                "queries[0] must be a string",
                null,
            ).contains("plain JSON string"),
        )
        assertEquals(
            "",
            AiUpdatePolicy.repairHint(AiTask.MenuRebuild, "something else", null),
        )
    }

    @Test
    fun shapeDescriptionNamesTypesButNeverValues() {
        val raw = """{"task":"menu_rebuild","baseGeneration":"3","items":[],"categories":null}"""
        val shape = AiUpdatePolicy.describeShape(raw)
        assertTrue(shape.contains("task:string"))
        assertTrue(shape.contains("baseGeneration:string"))
        assertTrue(shape.contains("items:array"))
        assertTrue(shape.contains("categories:null"))
        assertTrue(!shape.contains("menu_rebuild"))
        assertEquals("not a JSON object", AiUpdatePolicy.describeShape("hello"))
    }
}
