package com.example.feeder.menu

import org.junit.Assert.assertEquals
import org.junit.Test

class LabelPolicyTest {

    @Test
    fun `labels are canonical and stable`() {
        assertEquals("rain world", LabelPolicy.canonicalLabel("  Rain   World "))
        assertEquals("rain world", LabelPolicy.canonicalLabel("#Rain World"))
        assertEquals("minecraft", LabelPolicy.canonicalLabel("MINECRAFT"))
        assertEquals("", LabelPolicy.canonicalLabel("   "))
    }
}
