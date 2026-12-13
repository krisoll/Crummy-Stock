package com.example.stockapplication

import com.example.stockapplication.data.update.cleanReleaseNotes
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The changelog popup is the one place release notes are shown to a shopkeeper rather than a
 * developer, so Markdown noise (heading markers, bold, links, GitHub's "Full Changelog" line)
 * must not reach the dialog.
 */
class ChangelogNotesTest {

    @Test
    fun `markdown is reduced to readable bullets and headings`() {
        val raw = """
            ## What's Changed
            * Add **barcode scanning** by @a in #1
            * Fix [sale crash](https://github.com/krisoll/Crummy-Stock/pull/2) by @b in #2
            ### Fixes
            - Handle `null` product names
            **Full Changelog**: https://github.com/krisoll/Crummy-Stock/compare/v1@v2
        """.trimIndent()

        assertEquals(
            """
            • Add barcode scanning by @a in #1
            • Fix sale crash by @b in #2
            Fixes
            • Handle null product names
            """.trimIndent(),
            cleanReleaseNotes(raw),
        )
    }

    @Test
    fun `blank notes stay blank so the dialog can use its fallback`() {
        assertEquals("", cleanReleaseNotes(""))
        assertEquals("", cleanReleaseNotes("   \n\n"))
    }

    @Test
    fun `plain notes are left alone`() {
        assertEquals(
            "Fixed a crash when saving a sale.",
            cleanReleaseNotes("Fixed a crash when saving a sale."),
        )
    }
}
