package com.example.stockapplication.ui.screens

import android.net.Uri
import androidx.compose.runtime.saveable.listSaver
import com.example.stockapplication.data.MaterialUnit
import com.example.stockapplication.data.ProductMaterial

/**
 * Everything the add/edit product form collects, in one value.
 *
 * Introduced so the screen's save callbacks stay readable as the form grew (photo, category, ...)
 * instead of turning into a six-positional-argument lambda that is easy to get wrong at the call
 * site in `StockApp`.
 *
 * @param imagePath file name of a photo that is already stored, kept by the form.
 * @param pickedImage a freshly picked image that has **not** been copied yet. The ViewModel does
 *                    that copy, because only it can outlive a configuration change mid-save.
 */
data class ProductDraft(
    val barcode: String,
    val name: String,
    val priceCents: Long,
    val quantity: Int,
    val categoryId: Long?,
    val imagePath: String?,
    val pickedImage: Uri? = null,
    /** True when the user removed the existing photo, so the saved product should have none. */
    val imageCleared: Boolean = false,
    /**
     * The product's tag ids, as selected in the form.
     *
     * Empty whenever tagging is switched off, which is also what a product with no tags looks
     * like — the save path only writes tags when the feature is on, so an empty set chosen on a
     * device that does not show tags can never wipe the ones a backup restored.
     */
    val tagIds: Set<Long> = emptySet(),
    /**
     * The product's recipe, as edited in the form.
     *
     * Written unconditionally, unlike [tagIds]: costing has no on/off setting, so an empty list
     * genuinely means "this product is made from nothing as far as the shop has recorded".
     */
    val recipe: List<RecipeDraft> = emptyList(),
) {
    /** The photo value to persist, before any newly picked image has been copied in. */
    val resolvedImagePath: String? get() = if (imageCleared) null else imagePath
}

/**
 * One editable recipe line.
 *
 * The quantity is held as **text** rather than a number for the same reason `priceText` is: while
 * the user is typing "0.05" every intermediate state ("0", "0.", "0.0") is not a number, and a
 * numeric field would either fight the keystrokes or refuse to show them. Parsing happens once,
 * on save, through [toMilliOrNull].
 */
data class RecipeDraft(
    /** Null only for a line whose material has since been deleted. */
    val materialId: Long?,
    val materialName: String,
    val unit: MaterialUnit = MaterialUnit.PIECE,
    val customUnit: String = "",
    val quantityText: String = "",
) {
    /** The parsed quantity, or null when the text is not a valid amount. */
    val quantityMilli: Long? get() = quantityText.toMilliOrNull()

    /** True when the line can be saved: it names a material and has a positive quantity. */
    val isComplete: Boolean get() = materialName.isNotBlank() && (quantityMilli ?: 0L) > 0L

    /** Rebuilds the row to persist, or null when the line is not yet usable. */
    fun toProductMaterial(productId: Long): ProductMaterial? {
        val milli = quantityMilli ?: return null
        if (milli <= 0L) return null
        return ProductMaterial(
            productId = productId,
            materialId = materialId,
            materialName = materialName,
            unit = unit,
            customUnit = customUnit,
            quantityMilli = milli,
        )
    }

    companion object {
        /** Seeds a form row from a stored recipe line. */
        fun from(line: ProductMaterial): RecipeDraft = RecipeDraft(
            materialId = line.materialId,
            materialName = line.materialName,
            unit = line.unit,
            customUnit = line.customUnit,
            quantityText = formatQuantityInput(line.quantityMilli),
        )
    }
}

/**
 * Survives a rotation mid-edit.
 *
 * A `data class` is not `Bundle`-storable, so the list is flattened to strings and rebuilt. Five
 * fields per line, in a fixed order — the `chunked(5)` below is the contract between the two
 * halves and must change with it.
 */
val RecipeDraftListSaver = listSaver<List<RecipeDraft>, String>(
    save = { recipe ->
        recipe.flatMap { line ->
            listOf(
                line.materialId?.toString().orEmpty(),
                line.materialName,
                line.unit.name,
                line.customUnit,
                line.quantityText,
            )
        }
    },
    restore = { flat ->
        flat.chunked(5).mapNotNull { chunk ->
            if (chunk.size != 5) return@mapNotNull null
            RecipeDraft(
                materialId = chunk[0].toLongOrNull(),
                materialName = chunk[1],
                unit = MaterialUnit.fromId(chunk[2]),
                customUnit = chunk[3],
                quantityText = chunk[4],
            )
        }
    },
)

/**
 * Parses "0.05", "0,05", "1" or "2.5" into thousandths of a unit.
 *
 * Three decimals because that is the precision a recipe actually needs — a gram of a kilogram, a
 * millilitre of a litre. Anything beyond the third decimal is truncated rather than rejected, which
 * matches how [String.toCentsOrNull] treats a third decimal place on money.
 *
 * Returns null for anything that is not a non-negative number, including a lone ".".
 */
internal fun String.toMilliOrNull(): Long? {
    val normalized = trim().replace(',', '.')
    if (normalized.isEmpty()) return null
    if (normalized.count { it == '.' } > 1) return null
    val parts = normalized.split('.')
    val whole = parts[0].ifEmpty { "0" }.toLongOrNull() ?: return null
    val fraction = if (parts.size == 2) {
        parts[1].take(3).padEnd(3, '0').toLongOrNull() ?: return null
    } else 0L
    if (whole < 0 || fraction < 0) return null
    // A quantity large enough to overflow this multiply would be a typo, not a recipe.
    if (whole > MAX_WHOLE_UNITS) return null
    return whole * 1000 + fraction
}

/** Three decimals trimmed of trailing zeros, so 50 reads "0.05" and 2000 reads "2". */
internal fun formatQuantityInput(quantityMilli: Long): String {
    val safe = quantityMilli.coerceAtLeast(0L)
    val whole = safe / 1000
    val fraction = safe % 1000
    if (fraction == 0L) return whole.toString()
    val decimals = fraction.toString().padStart(3, '0').trimEnd('0')
    return "$whole.$decimals"
}

/** Ceiling for the whole part of a quantity; 1,000,000 units is already absurd for a shop. */
private const val MAX_WHOLE_UNITS = 1_000_000L
