package com.example.stockapplication.data

import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * One material used to make one product — a line of that product's recipe.
 *
 * ## Why this table exists
 *
 * Products and materials were two separate worlds: a product had a selling price and no cost, a
 * material had a purchase history and no relationship to what it was used for. The shop could say
 * "this standee sells for $2000" and "I paid $8000 for a kilo of filament", but not "this standee
 * costs me $300 to make", which is the number that decides whether it is worth making at all.
 *
 * ## What it deliberately does not do
 *
 * **Selling a product does not consume material stock.** This is a costing model, not a production
 * ledger. Consumption would need a movement table to stay correct across undo, corrections and
 * restored backups — the v1 supplies design called that out as the one thing that could not be
 * added without a new table, and it is still true. Keeping recipes read-only with respect to stock
 * means a wrong recipe can never corrupt an inventory count.
 *
 * ## Snapshots
 *
 * [materialName], [unit] and [customUnit] are copies of the material at the time the line was
 * added, for the same reason [MaterialEntryLine] keeps them: deleting or renaming a material must
 * not silently rewrite what a recipe said. When the material is deleted its id becomes null and
 * the line is shown as dangling, contributing nothing to the cost, rather than disappearing.
 */
@Entity(
    tableName = "product_materials",
    foreignKeys = [
        ForeignKey(
            entity = Product::class,
            parentColumns = ["id"],
            childColumns = ["productId"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = Material::class,
            parentColumns = ["id"],
            childColumns = ["materialId"],
            onDelete = ForeignKey.SET_NULL,
        ),
    ],
    indices = [
        Index(value = ["productId", "materialId"], unique = true),
        Index("materialId"),
    ]
)
data class ProductMaterial(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val productId: Long,
    /** Null once the material has been deleted; the snapshot columns still describe it. */
    val materialId: Long?,
    /** Material name at the time this line was added. */
    val materialName: String,
    val unit: MaterialUnit = MaterialUnit.PIECE,
    /** Snapshot of [Material.customUnit]; only meaningful when [unit] is [MaterialUnit.OTHER]. */
    val customUnit: String = "",
    /**
     * How much material one unit of the product uses, in **thousandths** of [unit].
     *
     * Thousandths rather than a whole number because recipes routinely need fractions: 50 means
     * 0.05 kg of filament per standee. Storing a whole `Int` would force the shop to record a
     * recipe in grams and hope they never switched to kilograms, and storing a `Double` would mean
     * migrating every existing quantity in the supplies feature. Thousands keeps money arithmetic
     * integral and leaves every existing column alone.
     */
    val quantityMilli: Long = 0L,
    /**
     * Global identity for sync (docs/SYNC.md §2). The `(productId, materialId)` pair is unique only
     * within one device, so the recipe line itself travels by uuid (§5: `recipes` live on the
     * product record, keyed by `materialUuid`).
     */
    val uuid: String = "",
    /** Epoch millis of the last change this record admits to (§5). */
    val at: Long = 0L,
    /** 1 while an edit here has not been committed to the hub (§6.11). Local-only flag. */
    val dirty: Int = 0,
)

/**
 * A recipe line joined to the material's current derived unit cost.
 *
 * [lastUnitCostCents] is null in two different situations that the UI must tell apart: the
 * material has never been purchased, or the material was deleted and the line is dangling. In both
 * cases the line contributes nothing and the product's cost is reported as incomplete — see
 * [RecipeCost].
 */
data class ProductRecipeLine(
    @Embedded val line: ProductMaterial,
    val lastUnitCostCents: Long?,
)

/**
 * The cost of making one unit of a product, derived from its recipe.
 *
 * @param costCents the computed cost, or null when it cannot be known — no recipe, or at least one
 *   line with no purchase price behind it. Never 0 as a stand-in for "unknown": a wrong zero reads
 *   as infinitely profitable, which is worse than admitting the number is missing.
 * @param missingMaterials names of the lines that could not be priced, for the message shown in
 *   the editor. Empty when [isComplete] is true.
 */
data class ProductCost(
    val costCents: Long?,
    val isComplete: Boolean,
    val missingMaterials: List<String>,
)

/**
 * The cost maths, kept pure.
 *
 * No Android types and no Room, so [costOf] can be exercised directly in unit tests — the same
 * split that keeps [PromoEngine] honest. Every rule about rounding and missing prices lives here
 * rather than in a ViewModel, because this is the number a shopkeeper will make decisions on.
 */
object RecipeCost {

    /** One material unit is 1000 thousandths, so this is the divisor when rounding to cents. */
    private const val MILLI = 1000L

    /**
     * Sums the recipe and rounds once at the end.
     *
     * Rounding per line and then adding would let a five-line recipe drift by up to five cents,
     * which is invisible on one product and wrong across a catalogue. The sum is done in `Long`
     * because `quantityMilli * unitCost` overflows an `Int` for ordinary values — 1 kg at $8000
     * with three decimals is already 8_000_000 before any multiplication by quantity.
     */
    fun costOf(lines: List<ProductRecipeLine>): ProductCost {
        if (lines.isEmpty()) {
            // No recipe is "cost unknown", not "costs nothing". Returned as incomplete so a caller
            // that only looks at costCents cannot accidentally render a 100% margin.
            return ProductCost(costCents = null, isComplete = false, missingMaterials = emptyList())
        }

        var totalMilliCents = 0L
        val missing = mutableListOf<String>()

        for (line in lines) {
            val unitCost = line.lastUnitCostCents
            if (unitCost == null) {
                missing += line.line.materialName
                continue
            }
            totalMilliCents += line.line.quantityMilli * unitCost
        }

        if (missing.isNotEmpty()) {
            return ProductCost(costCents = null, isComplete = false, missingMaterials = missing)
        }

        return ProductCost(
            costCents = roundHalfUp(totalMilliCents),
            isComplete = true,
            missingMaterials = emptyList(),
        )
    }

    /**
     * Margin as basis points of the selling price, or null when it cannot be expressed.
     *
     * Basis points rather than a float percentage because the rest of the app stores money-derived
     * ratios that way ([Promo.discountPercentBasisPoints]) and the formatting helpers already
     * exist. Null when the price is zero — there is no meaningful margin on a free product, and
     * dividing by it would throw.
     */
    fun marginBasisPoints(costCents: Long?, priceCents: Long): Int? {
        if (costCents == null || priceCents <= 0L) return null
        val margin = priceCents - costCents
        // Long arithmetic then a single narrowing: cost and price are both cents, so the product
        // fits comfortably, but Int math would truncate the division before it mattered.
        return ((margin * 10_000L) / priceCents).toInt()
    }

    /** Thousandths to the nearest cent, halves away from zero. */
    private fun roundHalfUp(milliCents: Long): Long {
        val negative = milliCents < 0
        val magnitude = if (negative) -milliCents else milliCents
        val rounded = (magnitude + MILLI / 2) / MILLI
        return if (negative) -rounded else rounded
    }
}
