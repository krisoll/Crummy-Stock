package com.example.stockapplication

import com.example.stockapplication.data.ProductCost
import com.example.stockapplication.data.ProductMaterial
import com.example.stockapplication.data.ProductRecipeLine
import com.example.stockapplication.data.RecipeCost
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The arithmetic behind every cost and margin figure the app displays.
 *
 * Lives in its own test class rather than being exercised through the ViewModel because a wrong
 * number here is not a rendering bug — it is a shopkeeper pricing a product on a figure that
 * silently disagrees with what they actually paid.
 */
class RecipeCostTest {

    /** A recipe line using 1 whole unit of a material that last cost [unitCostCents]. */
    private fun line(
        name: String = "Filament",
        quantityMilli: Long = 1_000L,
        unitCostCents: Long? = 800L,
    ) = ProductRecipeLine(
        line = ProductMaterial(
            productId = 1L,
            materialId = 1L,
            materialName = name,
            quantityMilli = quantityMilli,
        ),
        lastUnitCostCents = unitCostCents,
    )

    // ---- costOf -----------------------------------------------------------

    @Test
    fun `no recipe reports an unknown cost rather than zero`() {
        val cost = RecipeCost.costOf(emptyList())

        // A zero here would render as 100% margin, which is the single most misleading number this
        // feature could produce: it would tell the shop every uncosted product is pure profit.
        assertNull(cost.costCents)
        assertFalse(cost.isComplete)
        assertTrue(cost.missingMaterials.isEmpty())
    }

    @Test
    fun `one whole unit costs exactly the unit cost`() {
        val cost = RecipeCost.costOf(listOf(line(quantityMilli = 1_000L, unitCostCents = 800L)))

        assertEquals(800L, cost.costCents)
        assertTrue(cost.isComplete)
    }

    @Test
    fun `a fractional quantity is scaled down`() {
        // 0.05 of a kilo at 8000 cents per kilo is 400 cents.
        val cost = RecipeCost.costOf(listOf(line(quantityMilli = 50L, unitCostCents = 8_000L)))

        assertEquals(400L, cost.costCents)
    }

    @Test
    fun `a quantity above one multiplies up`() {
        // 2.5 units at 400 cents each is 1000 cents.
        val cost = RecipeCost.costOf(listOf(line(quantityMilli = 2_500L, unitCostCents = 400L)))

        assertEquals(1_000L, cost.costCents)
    }

    @Test
    fun `several lines are summed`() {
        val cost = RecipeCost.costOf(
            listOf(
                line(name = "Filament", quantityMilli = 1_000L, unitCostCents = 800L),
                line(name = "Bag", quantityMilli = 1_000L, unitCostCents = 150L),
                line(name = "Label", quantityMilli = 2_000L, unitCostCents = 25L),
            )
        )

        assertEquals(800L + 150L + 50L, cost.costCents)
        assertTrue(cost.isComplete)
    }

    @Test
    fun `a half cent rounds up`() {
        // 1 thousandth of a unit at 500 cents is 0.5 cents, which rounds away from zero to 1.
        val cost = RecipeCost.costOf(listOf(line(quantityMilli = 1L, unitCostCents = 500L)))

        assertEquals(1L, cost.costCents)
    }

    @Test
    fun `just under a half cent rounds down`() {
        // 0.4 of a cent rounds to nothing rather than to 1.
        val cost = RecipeCost.costOf(listOf(line(quantityMilli = 1L, unitCostCents = 400L)))

        assertEquals(0L, cost.costCents)
    }

    @Test
    fun `rounding happens once on the total, not per line`() {
        // Three lines each contributing 0.4 cents. Rounding each down would give 0; rounding each
        // up would give 3. Summing first gives 1.2, which rounds to 1 — the only defensible answer.
        val cost = RecipeCost.costOf(
            listOf(
                line(name = "A", quantityMilli = 1L, unitCostCents = 400L),
                line(name = "B", quantityMilli = 1L, unitCostCents = 400L),
                line(name = "C", quantityMilli = 1L, unitCostCents = 400L),
            )
        )

        assertEquals(1L, cost.costCents)
    }

    @Test
    fun `large quantities do not overflow`() {
        // 1000 whole units at 1,000,000 cents each is 1e9 cents; the intermediate in milli-cents is
        // 1e12, which overflows an Int. This is why the sum is done in Long.
        val cost = RecipeCost.costOf(
            listOf(line(quantityMilli = 1_000_000L, unitCostCents = 1_000_000L))
        )

        assertEquals(1_000_000_000L, cost.costCents)
    }

    // ---- Missing prices ---------------------------------------------------

    @Test
    fun `a material with no purchase makes the cost unknown`() {
        val cost = RecipeCost.costOf(
            listOf(line(name = "Filament", quantityMilli = 1_000L, unitCostCents = null))
        )

        assertNull(cost.costCents)
        assertFalse(cost.isComplete)
        assertEquals(listOf("Filament"), cost.missingMaterials)
    }

    @Test
    fun `one unpriced line invalidates an otherwise priced recipe`() {
        // Reporting a partial total would look complete while quietly omitting a real cost.
        val cost = RecipeCost.costOf(
            listOf(
                line(name = "Filament", quantityMilli = 1_000L, unitCostCents = 800L),
                line(name = "Bag", quantityMilli = 1_000L, unitCostCents = null),
            )
        )

        assertNull(cost.costCents)
        assertFalse(cost.isComplete)
        assertEquals(listOf("Bag"), cost.missingMaterials)
    }

    @Test
    fun `every unpriced line is named`() {
        val cost = RecipeCost.costOf(
            listOf(
                line(name = "Filament", unitCostCents = null),
                line(name = "Bag", unitCostCents = null),
            )
        )

        assertEquals(listOf("Filament", "Bag"), cost.missingMaterials)
    }

    // ---- marginBasisPoints ------------------------------------------------

    @Test
    fun `margin is a percentage of the selling price`() {
        // Sells for 1000, costs 300: 700 of margin is 70%, or 7000 basis points.
        assertEquals(7_000, RecipeCost.marginBasisPoints(costCents = 300L, priceCents = 1_000L))
    }

    @Test
    fun `selling at cost is a zero margin`() {
        assertEquals(0, RecipeCost.marginBasisPoints(costCents = 1_000L, priceCents = 1_000L))
    }

    @Test
    fun `selling below cost is a negative margin`() {
        // Costing 1500 against a 1000 price is -50%. Signed rather than clamped: a product losing
        // money is exactly what this feature exists to reveal.
        assertEquals(-5_000, RecipeCost.marginBasisPoints(costCents = 1_500L, priceCents = 1_000L))
    }

    @Test
    fun `an unknown cost has no margin`() {
        assertNull(RecipeCost.marginBasisPoints(costCents = null, priceCents = 1_000L))
    }

    @Test
    fun `a zero price has no margin`() {
        // Guards the division. An unpriced product has no meaningful margin, and returning 0 would
        // render as "breaks even" rather than "not priced yet".
        assertNull(RecipeCost.marginBasisPoints(costCents = 0L, priceCents = 0L))
    }

    @Test
    fun `a negative price has no margin`() {
        assertNull(RecipeCost.marginBasisPoints(costCents = 100L, priceCents = -1L))
    }

    @Test
    fun `a large price does not overflow the basis point multiplication`() {
        // 1e9 cents of margin across a 1e9 cent price; the intermediate is 1e13, past Int range.
        val margin = RecipeCost.marginBasisPoints(costCents = 0L, priceCents = 1_000_000_000L)

        assertEquals(10_000, margin)
    }

    // ---- The two together -------------------------------------------------

    @Test
    fun `a costed product produces both a cost and a margin`() {
        val lines = listOf(line(quantityMilli = 50L, unitCostCents = 8_000L))
        val cost: ProductCost = RecipeCost.costOf(lines)

        assertEquals(400L, cost.costCents)
        assertEquals(8_000, RecipeCost.marginBasisPoints(cost.costCents, priceCents = 2_000L))
    }
}
