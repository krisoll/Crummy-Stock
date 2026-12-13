package com.example.stockapplication

import com.example.stockapplication.data.Product
import com.example.stockapplication.data.filterProducts
import com.example.stockapplication.data.matchesSearchQuery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The "Add from inventory" sheet filters by a category chip *and* a free-text search box.
 *
 * These tests pin down the combination rule (AND) and that both name and barcode are searched,
 * since a shopkeeper may type either.
 */
class ProductSearchFilterTest {

    private fun product(id: Long, name: String, barcode: String = "BC-$id", categoryId: Long? = null) =
        Product(
            id = id,
            barcode = barcode,
            name = name,
            categoryId = categoryId,
        )

    private val cola = product(1, "Cola", barcode = "111", categoryId = 10L)
    private val dietCola = product(2, "Diet Cola", barcode = "222", categoryId = 10L)
    private val bread = product(3, "Bread", barcode = "333", categoryId = 20L)
    private val all = listOf(cola, dietCola, bread)

    @Test
    fun blankQueryMatchesEverything() {
        assertTrue(matchesSearchQuery(cola, ""))
        assertTrue(matchesSearchQuery(cola, "   "))
    }

    @Test
    fun matchesNameCaseInsensitively() {
        assertTrue(matchesSearchQuery(cola, "col"))
        assertTrue(matchesSearchQuery(cola, "COLA"))
        assertFalse(matchesSearchQuery(cola, "bread"))
    }

    @Test
    fun matchesBarcode() {
        assertTrue(matchesSearchQuery(cola, "111"))
        assertTrue(matchesSearchQuery(cola, "11"))
    }

    @Test
    fun queryIsTrimmed() {
        assertTrue(matchesSearchQuery(cola, "  cola  "))
    }

    @Test
    fun matchesWordsInAnyOrder() {
        // The exact name is "Diet Cola"; a shopkeeper may type the words the other way round.
        assertTrue(matchesSearchQuery(dietCola, "cola diet"))
        assertTrue(matchesSearchQuery(dietCola, "  cola   diet "))
        assertFalse(matchesSearchQuery(cola, "cola diet"))
    }

    @Test
    fun matchesAcrossNameBarcodeAndCategory() {
        // One word from the category and one from the name both have to find their home.
        assertTrue(matchesSearchQuery(dietCola, "drinks cola", categoryName = "Drinks"))
        assertTrue(matchesSearchQuery(dietCola, "drinks 222", categoryName = "Drinks"))
        assertFalse(matchesSearchQuery(dietCola, "drinks 222", categoryName = null))
    }

    @Test
    fun ignoresAccentsInBothDirections() {
        val cafe = product(4, "Café", barcode = "444")
        assertTrue(matchesSearchQuery(cafe, "cafe"))
        assertTrue(matchesSearchQuery(cafe, "CAFÉ"))
        assertTrue(matchesSearchQuery(product(5, "Cafe", barcode = "555"), "café"))
    }

    @Test
    fun searchMatchesCategoryName() {
        val names = mapOf(10L to "Drinks", 20L to "Food")
        assertEquals(
            listOf("Cola", "Diet Cola"),
            filterProducts(all, selectedCategoryId = null, query = "drinks", categoryNames = names)
                .map { it.name },
        )
        assertEquals(
            listOf("Bread"),
            filterProducts(all, selectedCategoryId = null, query = "food", categoryNames = names)
                .map { it.name },
        )
    }

    @Test
    fun searchNarrowsTheWholeList() {
        val result = filterProducts(all, selectedCategoryId = null, query = "cola")
        assertEquals(listOf("Cola", "Diet Cola"), result.map { it.name })
    }

    @Test
    fun searchAndCategoryCombineWithAnd() {
        // "cola" matches both drinks, but the Food chip excludes them.
        assertEquals(
            emptyList<Product>(),
            filterProducts(all, selectedCategoryId = 20L, query = "cola")
        )
        // Bread matches neither the Drinks chip nor the query.
        assertEquals(
            listOf("Cola", "Diet Cola"),
            filterProducts(all, selectedCategoryId = 10L, query = "cola").map { it.name }
        )
    }

    @Test
    fun noResultsWhenNothingMatches() {
        assertTrue(filterProducts(all, selectedCategoryId = null, query = "zzz").isEmpty())
    }

    @Test
    fun searchByBarcodeFindsTheProduct() {
        assertEquals(
            listOf("Bread"),
            filterProducts(all, selectedCategoryId = null, query = "333").map { it.name }
        )
    }
}
