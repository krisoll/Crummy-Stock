package com.example.stockapplication

import com.example.stockapplication.data.capitalizeProductTitle
import org.junit.Assert.assertEquals
import org.junit.Test

class ProductTitlesTest {
    @Test
    fun `first character is uppercased safely`() {
        assertEquals("Chicle", capitalizeProductTitle("  chicle"))
        assertEquals("Érase una vez", capitalizeProductTitle("érase una vez"))
        assertEquals("", capitalizeProductTitle("   "))
        assertEquals("🎉 Fiesta", capitalizeProductTitle("🎉 fiesta"))
    }
}
