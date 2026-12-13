package com.example.stockapplication

import com.example.stockapplication.data.update.UpdateRelease
import com.example.stockapplication.data.update.compareVersionNames
import com.example.stockapplication.data.update.isVersionNewer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The updater's decision has to be conservative: a tag it cannot order must never make the app
 * offer something older than what is installed, and a release without an APK must never become
 * a dialog whose only outcome is a failed install.
 */
@RunWith(RobolectricTestRunner::class)
class UpdateReleaseTest {

    @Test
    fun `a later patch is newer`() {
        assertTrue(isVersionNewer("1.0.1", "1.0.0"))
        assertTrue(isVersionNewer("v1.2.0", "1.1.9"))
        assertTrue(isVersionNewer("2.0.0", "1.99.99"))
    }

    @Test
    fun `the same version is not newer`() {
        assertEquals(0, compareVersionNames("1.2.3", "v1.2.3"))
        assertTrue(!isVersionNewer("1.2.3", "1.2.3"))
    }

    @Test
    fun `a missing component counts as zero`() {
        assertEquals(0, compareVersionNames("1.2", "1.2.0"))
        assertTrue(isVersionNewer("1.2.1", "1.2"))
    }

    @Test
    fun `a stable release replaces a pre-release of the same number`() {
        assertTrue(isVersionNewer("1.2.3", "1.2.3-beta.1"))
        assertTrue(!isVersionNewer("1.2.3-beta.1", "1.2.3"))
    }

    @Test
    fun `a malformed tag is never treated as newer`() {
        assertTrue(!isVersionNewer("release-latest", "1.0.0"))
        assertTrue(!isVersionNewer("1.0.0", "release-latest"))
    }

    @Test
    fun `release json picks the update assets and ignores sources`() {
        val json = JSONObject(
            """
            {
              "tag_name": "v1.2.3",
              "name": "Crummy Stock 1.2.3",
              "body": "What changed",
              "assets": [
                {
                  "name": "CrummyStock-1.2.3.apk",
                  "size": 1234,
                  "browser_download_url": "https://github.com/krisoll/Crummy-Stock/releases/download/v1.2.3/CrummyStock-1.2.3.apk",
                  "digest": "sha256:abc123"
                },
                {
                  "name": "CrummyStock-1.2.3.apk.sha256",
                  "size": 90,
                  "browser_download_url": "https://example.invalid/checksum"
                }
              ]
            }
            """.trimIndent()
        )

        val release = UpdateRelease.fromApiJson(json)
        assertEquals("v1.2.3", release?.tagName)
        assertEquals("1.2.3", release?.versionName)
        assertEquals("Crummy Stock 1.2.3", release?.title)
        assertEquals("What changed", release?.notes)
        assertEquals("CrummyStock-1.2.3.apk", release?.apkName)
        assertEquals(1234L, release?.apkSizeBytes)
        assertEquals("sha256:abc123", release?.apkDigest)
    }

    @Test
    fun `a release without an apk is not an update`() {
        val json = JSONObject(
            """
            {
              "tag_name": "v1.2.3",
              "assets": [
                {
                  "name": "source.zip",
                  "browser_download_url": "https://example.invalid/source.zip"
                }
              ]
            }
            """.trimIndent()
        )
        assertNull(UpdateRelease.fromApiJson(json))
    }
}
