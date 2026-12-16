package com.example.feeder.ai

import com.example.feeder.menu.MenuPolicy
import com.example.feeder.storage.StoredMenuItem
import com.example.feeder.storage.StoredUserProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MenuCategorizationPolicyTest {

    private fun profile(vararg items: StoredMenuItem) = StoredUserProfile(menuItems = items.toList())

    private fun item(
        id: String,
        topic: String,
        category: String = "",
        categorySource: String = "",
    ) = StoredMenuItem(
        id = id,
        topic = topic,
        category = category,
        categorySource = categorySource,
    )

    @Test
    fun assignsCategoriesToUncategorizedItems() {
        val menu = profile(item("1", "rain world"), item("2", "cloud rap"))
        val result = MenuCategorizationPolicy.toOperations(
            menu,
            CategorizationOutput(
                listOf(
                    CategoryAssignment("1", "Gaming"),
                    CategoryAssignment("2", "Music"),
                ),
            ),
        )
        assertEquals(2, result.operations.size)
        assertEquals(
            listOf("1", "2"),
            result.operations.map { (it as MenuOperation.Recategorize).id },
        )
    }

    @Test
    fun neverOverwritesAUserCategory() {
        val menu = profile(item("1", "rain world", "Indie", MenuPolicy.CATEGORY_SOURCE_USER))
        val result = MenuCategorizationPolicy.toOperations(
            menu,
            CategorizationOutput(listOf(CategoryAssignment("1", "Gaming"))),
        )
        assertTrue(result.operations.isEmpty())
        assertEquals(1, result.skipped.size)
    }

    @Test
    fun fillsABlankCategoryEvenOnAUserTopic() {
        val menu = profile(item("1", "rain world").copy(source = "USER"))
        val result = MenuCategorizationPolicy.toOperations(
            menu,
            CategorizationOutput(listOf(CategoryAssignment("1", "Gaming"))),
        )
        assertEquals(1, result.operations.size)
    }

    @Test
    fun aiCategoryMayBeImproved() {
        val menu = profile(
            item("1", "rain world", "Games", MenuPolicy.CATEGORY_SOURCE_AI),
        )
        val result = MenuCategorizationPolicy.toOperations(
            menu,
            CategorizationOutput(listOf(CategoryAssignment("1", "Gaming"))),
        )
        assertEquals(1, result.operations.size)
    }

    @Test
    fun unknownAndDuplicateIdsAreHandled() {
        val menu = profile(item("1", "rain world"))
        val result = MenuCategorizationPolicy.toOperations(
            menu,
            CategorizationOutput(
                listOf(
                    CategoryAssignment("missing", "Gaming"),
                    CategoryAssignment("1", "Gaming"),
                    CategoryAssignment("1", "Music"),
                ),
            ),
        )
        assertEquals(1, result.operations.size)
        assertEquals("Gaming", (result.operations.first() as MenuOperation.Recategorize).category)
        assertEquals(1, result.skipped.size)
    }

    @Test
    fun blankAndUnchangedCategoriesAreSkipped() {
        val menu = profile(item("1", "rain world", "Gaming", MenuPolicy.CATEGORY_SOURCE_AI))
        val blank = MenuCategorizationPolicy.toOperations(
            menu,
            CategorizationOutput(listOf(CategoryAssignment("1", "   "))),
        )
        assertTrue(blank.operations.isEmpty())
        assertEquals(1, blank.skipped.size)
        val same = MenuCategorizationPolicy.toOperations(
            menu,
            CategorizationOutput(listOf(CategoryAssignment("1", "Gaming"))),
        )
        assertTrue(same.operations.isEmpty())
        assertTrue(same.skipped.isEmpty())
    }

    @Test
    fun categoryIsNormalizedAndBounded() {
        val menu = profile(item("1", "rain world"))
        val long = "  A   very\tlong " + "x".repeat(100)
        val result = MenuCategorizationPolicy.toOperations(
            menu,
            CategorizationOutput(listOf(CategoryAssignment("1", long))),
        )
        val category = (result.operations.first() as MenuOperation.Recategorize).category
        assertEquals(MenuPolicy.MAX_CATEGORY_LENGTH, category.length)
        assertTrue(!category.contains("  "))
        assertTrue(!category.contains("\t"))
    }

    @Test
    fun zeroCapReturnsNothing() {
        val menu = profile(item("1", "rain world"))
        val result = MenuCategorizationPolicy.toOperations(
            menu,
            CategorizationOutput(listOf(CategoryAssignment("1", "Gaming"))),
            maxOperations = 0,
        )
        assertTrue(result.operations.isEmpty())
    }
}
