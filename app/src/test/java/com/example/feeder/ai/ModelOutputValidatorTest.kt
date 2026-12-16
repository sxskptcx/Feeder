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
    fun `profile update accepts a valid response and dedupes labels`() {
        val raw = """
            {"task":"profile_update","baseGeneration":3,"summary":"likes games",
             "facets":[
               {"label":"rain world","kind":"subject","confidence":0.9,"aliases":["rainworld"]},
               {"label":"Rain World","kind":"topic"}
             ],
             "merges":[{"from":"binding isaac","into":"binding of isaac"}]}
        """.trimIndent()
        val output = accepted(
            ModelOutputValidator.validate(AiTask.ProfileUpdate, raw, expectedGeneration = 3),
        ) as ProfileUpdateOutput
        assertEquals(3L, output.baseGeneration)
        assertEquals(1, output.facets.size)
        assertEquals("rain world", output.facets.single().label)
        assertEquals(listOf("rainworld"), output.facets.single().aliases)
        assertEquals(1, output.merges.size)
    }

    @Test
    fun `profile update rejects stale empty and invalid responses`() {
        val stale = """{"task":"profile_update","baseGeneration":2,"summary":"x"}"""
        assertTrue(
            rejected(ModelOutputValidator.validate(AiTask.ProfileUpdate, stale, 3))
                .contains("stale"),
        )
        val empty = """{"task":"profile_update","baseGeneration":0}"""
        assertTrue(
            rejected(ModelOutputValidator.validate(AiTask.ProfileUpdate, empty))
                .contains("empty"),
        )
        val unknownKind = """
            {"task":"profile_update","baseGeneration":0,
             "facets":[{"label":"x","kind":"nonsense"}]}
        """.trimIndent()
        assertTrue(
            rejected(ModelOutputValidator.validate(AiTask.ProfileUpdate, unknownKind))
                .contains("kind"),
        )
        val cycle = """
            {"task":"profile_update","baseGeneration":0,
             "merges":[{"from":"a","into":"b"},{"from":"b","into":"a"}]}
        """.trimIndent()
        assertTrue(
            rejected(ModelOutputValidator.validate(AiTask.ProfileUpdate, cycle))
                .contains("cycle"),
        )
    }

    @Test
    fun `profile labels are truncated to the cap`() {
        val raw = """
            {"task":"profile_update","baseGeneration":0,
             "facets":[{"label":"${"x".repeat(100)}","kind":"topic"}]}
        """.trimIndent()
        val output = accepted(ModelOutputValidator.validate(AiTask.ProfileUpdate, raw))
            as ProfileUpdateOutput
        assertEquals(ModelOutputValidator.MAX_LABEL_CHARS, output.facets.single().label.length)
    }

    @Test
    fun `profile update caps the facet list`() {
        val facets = (0..ModelOutputValidator.MAX_PROFILE_FACETS)
            .joinToString(",") { """{"label":"f$it"}""" }
        val raw = """{"task":"profile_update","baseGeneration":0,"facets":[$facets]}"""
        assertTrue(
            rejected(ModelOutputValidator.validate(AiTask.ProfileUpdate, raw))
                .contains("too many"),
        )
    }

    @Test
    fun `menu proposal accepts all operation types`() {
        val raw = """
            {"task":"menu_proposal","baseGeneration":0,"operations":[
              {"op":"add","topic":"rain world","category":"Gaming","portion":4,
               "weight":0.7,"reason":"r"},
              {"op":"merge","from":"a","into":"b"},
              {"op":"recategorize","id":"m1","category":"Music"},
              {"op":"set_weight","id":"m1","weight":0.2}]}
        """.trimIndent()
        val output = accepted(ModelOutputValidator.validate(AiTask.MenuProposal, raw))
            as MenuProposalOutput
        assertEquals(4, output.operations.size)
        assertTrue(output.operations[0] is MenuOperation.Add)
        assertTrue(output.operations[1] is MenuOperation.Merge)
        assertTrue(output.operations[2] is MenuOperation.Recategorize)
        assertTrue(output.operations[3] is MenuOperation.SetWeight)
    }

    @Test
    fun `menu proposal rejects duplicates unknown ops and bad ranges`() {
        fun reason(vararg operations: String): String {
            val raw = """
                {"task":"menu_proposal","baseGeneration":0,"operations":[${operations.joinToString(",")}]}
            """.trimIndent()
            return rejected(ModelOutputValidator.validate(AiTask.MenuProposal, raw))
        }
        assertTrue(
            reason(
                """{"op":"add","topic":"X"}""",
                """{"op":"add","topic":"x"}""",
            ).contains("duplicates"),
        )
        assertTrue(reason("""{"op":"explode","id":"m1"}""").contains("unknown"))
        assertTrue(reason("""{"op":"add","topic":"X","portion":9}""").contains("portion"))
        assertTrue(reason("""{"op":"add","topic":"X","weight":1.5}""").contains("weight"))
        assertTrue(reason("""{"op":"set_weight","id":"m1"}""").contains("weight"))
        assertTrue(reason("""{"op":"merge","from":"a","into":"a"}""").contains("itself"))
    }

    @Test
    fun `categorization validates ids and duplicates`() {
        val valid = """
            {"task":"categorize_topics","assignments":[{"id":"m1","category":"Gaming"}]}
        """.trimIndent()
        val output = accepted(ModelOutputValidator.validate(AiTask.CategorizeTopics, valid))
            as CategorizationOutput
        assertEquals(1, output.assignments.size)

        val duplicate = """
            {"task":"categorize_topics",
             "assignments":[{"id":"m1","category":"A"},{"id":"m1","category":"B"}]}
        """.trimIndent()
        assertTrue(
            rejected(ModelOutputValidator.validate(AiTask.CategorizeTopics, duplicate))
                .contains("duplicates"),
        )
        val empty = """{"task":"categorize_topics","assignments":[]}"""
        assertTrue(
            rejected(ModelOutputValidator.validate(AiTask.CategorizeTopics, empty))
                .contains("no assignments"),
        )
    }

    @Test
    fun `queries dedupe bound cap and reject non-strings`() {
        val raw = """
            {"task":"generate_queries","queries":["  Rain World  ","rain world","",
             "${"x".repeat(100)}"]}
        """.trimIndent()
        val output = accepted(ModelOutputValidator.validate(AiTask.GenerateQueries, raw))
            as QuerySuggestionsOutput
        assertEquals(2, output.queries.size)
        assertEquals("Rain World", output.queries[0])
        assertEquals(ModelOutputValidator.MAX_QUERY_CHARS, output.queries[1].length)

        val tooMany = (0..ModelOutputValidator.MAX_QUERIES)
            .joinToString(",") { "\"q$it\"" }
        assertTrue(
            rejected(
                ModelOutputValidator.validate(
                    AiTask.GenerateQueries,
                    """{"task":"generate_queries","queries":[$tooMany]}""",
                ),
            ).contains("too many"),
        )
        assertTrue(
            rejected(
                ModelOutputValidator.validate(
                    AiTask.GenerateQueries,
                    """{"task":"generate_queries","queries":[1]}""",
                ),
            ).contains("string"),
        )
    }

    @Test
    fun `task envelope is required and must match`() {
        assertTrue(
            rejected(ModelOutputValidator.validate(AiTask.ProfileUpdate, "not json"))
                .contains("JSON"),
        )
        assertTrue(
            rejected(ModelOutputValidator.validate(AiTask.ProfileUpdate, """{"baseGeneration":0}"""))
                .contains("missing task"),
        )
        assertTrue(
            rejected(
                ModelOutputValidator.validate(
                    AiTask.ProfileUpdate,
                    """{"task":"menu_proposal","baseGeneration":0}""",
                ),
            ).contains("mismatch"),
        )
    }

    @Test
    fun `unknown future fields are ignored`() {
        val raw = """
            {"task":"profile_update","baseGeneration":0,"summary":"x",
             "future":{"nested":[1,2,3]}}
        """.trimIndent()
        assertTrue(
            accepted(ModelOutputValidator.validate(AiTask.ProfileUpdate, raw))
                is ProfileUpdateOutput,
        )
    }
}
