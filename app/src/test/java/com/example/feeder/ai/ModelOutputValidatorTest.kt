package com.example.feeder.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelOutputValidatorTest {

    private fun accepted(result: ValidationResult): AiOutput =
        (result as ValidationResult.Accepted).output

    private fun rejected(result: ValidationResult): String =
        (result as ValidationResult.Rejected).reason

    @Test
    fun `menu rebuild accepts and normalizes a valid answer`() {
        val raw = """
            {"task":"menu_rebuild","baseGeneration":"4",
             "categories":["Gaming","gaming","  "],
             "items":[
               {"topic":"minecraft","category":"Gaming","portion":3,"weight":0.8},
               {"topic":"Minecraft"},
               {"topic":"animals","category":"Animals","portion":5,"weight":1.0}
             ]}
        """.trimIndent()
        val output = accepted(
            ModelOutputValidator.validate(AiTask.MenuRebuild, raw, expectedGeneration = 4),
        ) as MenuRebuildOutput
        assertEquals(4L, output.baseGeneration)
        assertEquals(listOf("Gaming"), output.categories)
        assertEquals(listOf("minecraft", "animals"), output.items.map { it.topic })
        assertEquals(5, output.items[1].portion)
    }

    @Test
    fun `menu rebuild accepts explicit empty items as no-op and rejects hostile answers`() {
        assertTrue(
            rejected(
                ModelOutputValidator.validate(
                    AiTask.MenuRebuild,
                    """{"task":"menu_rebuild","baseGeneration":2,"items":[]}""",
                    3,
                ),
            ).contains("stale"),
        )
        assertTrue(
            rejected(
                ModelOutputValidator.validate(
                    AiTask.MenuRebuild,
                    """{"task":"menu_rebuild","baseGeneration":3}""",
                    3,
                ),
            ).contains("items"),
        )
        // Missing generation is fine when the caller has none either.
        val accepted = ModelOutputValidator.validate(
            AiTask.MenuRebuild,
            """{"task":"menu_rebuild","items":[{"topic":"minecraft"}]}""",
        )
        assertTrue(accepted is ValidationResult.Accepted)
        val empty = ModelOutputValidator.validate(
            AiTask.MenuRebuild,
            """{"task":"menu_rebuild","baseGeneration":3,"items":[]}""",
            3,
        )
        assertTrue(empty is ValidationResult.Accepted)
        assertTrue(((empty as ValidationResult.Accepted).output as MenuRebuildOutput).items.isEmpty())
        assertTrue(
            rejected(
                ModelOutputValidator.validate(
                    AiTask.MenuRebuild,
                    """{"task":"menu_rebuild","baseGeneration":3,"items":[{"topic":"x","portion":0}]}""",
                    3,
                ),
            ).contains("portion"),
        )
        assertTrue(
            rejected(
                ModelOutputValidator.validate(
                    AiTask.MenuRebuild,
                    """{"task":"menu_rebuild","baseGeneration":3,"items":[{"topic":"x","weight":2}]}""",
                    3,
                ),
            ).contains("weight"),
        )
    }

    @Test
    fun `missing generation is filled from the caller but a wrong one is rejected`() {
        val missing = """{"task":"menu_rebuild","items":[{"topic":"minecraft"}]}"""
        val filled = accepted(
            ModelOutputValidator.validate(AiTask.MenuRebuild, missing, expectedGeneration = 4),
        ) as MenuRebuildOutput
        assertEquals(4L, filled.baseGeneration)
        val wrong = """{"task":"menu_rebuild","baseGeneration":2,"items":[{"topic":"x"}]}"""
        assertTrue(
            rejected(ModelOutputValidator.validate(AiTask.MenuRebuild, wrong, 3))
                .contains("stale"),
        )
    }

    @Test
    fun `quoted generation is accepted and unparseable values fall back safely`() {
        val quoted = """{"task":"menu_rebuild","baseGeneration":"3","items":[{"topic":"x"}]}"""
        val output = accepted(
            ModelOutputValidator.validate(AiTask.MenuRebuild, quoted, expectedGeneration = 3),
        ) as MenuRebuildOutput
        assertEquals(3L, output.baseGeneration)
        for (bad in listOf("-1", "abc", "3.5")) {
            val raw = """{"task":"menu_rebuild","baseGeneration":"$bad","items":[{"topic":"x"}]}"""
            val fallback = accepted(
                ModelOutputValidator.validate(AiTask.MenuRebuild, raw),
            ) as MenuRebuildOutput
            assertEquals(0L, fallback.baseGeneration)
        }
    }

    @Test
    fun `menu labels are truncated to the cap`() {
        val raw = """
            {"task":"menu_rebuild","baseGeneration":0,
             "items":[{"topic":"${"x".repeat(100)}"}]}
        """.trimIndent()
        val output = accepted(ModelOutputValidator.validate(AiTask.MenuRebuild, raw))
            as MenuRebuildOutput
        assertEquals(ModelOutputValidator.MAX_LABEL_CHARS, output.items.single().topic.length)
    }

    @Test
    fun `task envelope is required and must match`() {
        assertTrue(
            rejected(ModelOutputValidator.validate(AiTask.RandomQueries, "not json"))
                .contains("JSON"),
        )
        assertTrue(
            rejected(ModelOutputValidator.validate(AiTask.RandomQueries, """{"queries":["x"]}"""))
                .contains("missing task"),
        )
        assertTrue(
            rejected(
                ModelOutputValidator.validate(
                    AiTask.MenuRebuild,
                    """{"task":"random_queries","queries":["x"]}""",
                ),
            ).contains("mismatch"),
        )
    }

    @Test
    fun `unknown future fields are ignored`() {
        val raw = """
            {"task":"menu_rebuild","baseGeneration":0,"items":[{"topic":"minecraft"}],
             "future":{"nested":[1,2,3]}}
        """.trimIndent()
        assertTrue(
            accepted(ModelOutputValidator.validate(AiTask.MenuRebuild, raw))
                is MenuRebuildOutput,
        )
    }

    @Test
    fun `random queries accept keyword objects and still filter them`() {
        val raw = """
            {"task":"random_queries","queries":[
              {"query":"slow food"},
              {"text":"ostrava slow food with zero visibility"},
              {"query":"How to cook a steak without oil?"},
              {"query":"slovakian slow food"}
            ]}
        """.trimIndent()
        val output = accepted(
            ModelOutputValidator.validate(AiTask.RandomQueries, raw),
        ) as RandomQueriesOutput
        assertEquals(
            listOf("slow food", "ostrava slow food zero", "slovakian slow food"),
            output.queries,
        )
    }

    @Test
    fun `random queries normalize model sentences into short keywords`() {
        val raw = """
            {"task":"random_queries","queries":[
              "Quick clip of a documentary on climate change in the 2010s",
              "Vlog on how to create a successful business using the latest trends in marketing",
              "How to cook a steak?"
            ]}
        """.trimIndent()
        val output = accepted(
            ModelOutputValidator.validate(AiTask.RandomQueries, raw),
        ) as RandomQueriesOutput
        assertEquals(listOf("climate change 2010s"), output.queries)
        assertTrue(output.queries.all { it.split(" ").size in 2..4 })
        assertTrue(output.queries.all { !it.contains("?") })
    }

    @Test
    fun `random queries drop conversational questions`() {
        val raw = """
            {"task":"random_queries","queries":[
              "Can you share some tips for surviving in Minecraft?",
              "How to improve your Minecraft skills over time?",
              "deep sea gigantism","medieval cooking"
            ]}
        """.trimIndent()
        val output = accepted(
            ModelOutputValidator.validate(AiTask.RandomQueries, raw),
        ) as RandomQueriesOutput
        assertEquals(listOf("deep sea gigantism", "medieval cooking"), output.queries)
    }

    @Test
    fun `random queries are validated deduped and capped`() {
        val raw = """{"task":"random_queries","queries":["deep sea","Deep Sea","","  ","medieval cooking"]}"""
        val output = accepted(
            ModelOutputValidator.validate(AiTask.RandomQueries, raw),
        ) as RandomQueriesOutput
        assertEquals(listOf("deep sea", "medieval cooking"), output.queries)
        assertTrue(
            rejected(
                ModelOutputValidator.validate(
                    AiTask.RandomQueries,
                    """{"task":"random_queries","queries":[]}""",
                ),
            ).contains("no plausible queries"),
        )
        assertTrue(
            rejected(
                ModelOutputValidator.validate(
                    AiTask.RandomQueries,
                    """{"task":"menu_rebuild","queries":["x"]}""",
                ),
            ).contains("task mismatch"),
        )
    }

    @Test
    fun `random queries drop placeholder junk instead of poisoning seeds`() {
        val raw = """
            {"task":"random_queries","queries":[
              "query1","query 2","example query","lorem ipsum","qwerty",
              "asdfgh","zzzzzz","topic","{\"task\":\"random_queries\"}",
              "deep sea gigantism","medieval bread baking"
            ]}
        """.trimIndent()
        val output = accepted(
            ModelOutputValidator.validate(AiTask.RandomQueries, raw),
        ) as RandomQueriesOutput
        assertEquals(
            listOf("deep sea gigantism", "medieval bread baking"),
            output.queries,
        )
        assertTrue(
            rejected(
                ModelOutputValidator.validate(
                    AiTask.RandomQueries,
                    """{"task":"random_queries","queries":["query1","example query","lorem ipsum"]}""",
                ),
            ).contains("no plausible queries"),
        )
    }
}
