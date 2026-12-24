package com.mlbb.draftassistant

import com.mlbb.draftassistant.sync.AppUpdater
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.URL
import java.security.MessageDigest

class AppUpdaterTest {

    @Test
    fun versionComparisonHandlesSuffixesAndRollovers() {
        assertTrue(AppUpdater.isNewerVersion("v1.0.5-autoupdate", "1.0.4-fix"))
        assertTrue(AppUpdater.isNewerVersion("v1.1.0", "1.0.9-fix"))
        assertTrue(AppUpdater.isNewerVersion("v2.0.0", "1.99.9"))
        assertFalse(AppUpdater.isNewerVersion("v1.0.4-fix", "1.0.4-fix"))
        assertFalse(AppUpdater.isNewerVersion("v1.0.3-fix", "1.0.4-fix"))
        assertFalse(AppUpdater.isNewerVersion("latest-data", "1.0.4-fix"))
    }

    @Test
    fun urlAllowlistRejectsHttpAndUntrustedHosts() {
        assertTrue(AppUpdater.isTrustedUpdateUrl(URL("https://api.github.com/repos/VII-XXIX/mlbb-draft-assistant/releases")))
        assertTrue(AppUpdater.isTrustedUpdateUrl(URL("https://github.com/VII-XXIX/mlbb-draft-assistant/releases/download/v1.0.5/app.apk")))
        assertTrue(AppUpdater.isTrustedUpdateUrl(URL("https://objects.githubusercontent.com/some/file.apk")))
        assertFalse(AppUpdater.isTrustedUpdateUrl(URL("http://github.com/VII-XXIX/mlbb-draft-assistant/releases/download/v1.0.5/app.apk")))
        assertFalse(AppUpdater.isTrustedUpdateUrl(URL("https://evil.example.com/app.apk")))
    }

    @Test
    fun findLatestApkReleaseSkipsDataDraftPrereleaseAndBadDigest() {
        val validSha = "a".repeat(64)
        val json = """
            [
              {"tag_name":"latest-data","draft":false,"prerelease":false,"assets":[{"name":"mlbb_bundle.json","size":100,"digest":"sha256:$validSha","browser_download_url":"https://github.com/VII-XXIX/mlbb-draft-assistant/releases/download/latest-data/mlbb_bundle.json"}]},
              {"tag_name":"v1.9.0-draft","draft":true,"prerelease":false,"assets":[{"name":"app.apk","size":1000,"digest":"sha256:$validSha","browser_download_url":"https://github.com/VII-XXIX/mlbb-draft-assistant/releases/download/v1.9.0/app.apk"}]},
              {"tag_name":"v1.8.0-beta","draft":false,"prerelease":true,"assets":[{"name":"app.apk","size":1000,"digest":"sha256:$validSha","browser_download_url":"https://github.com/VII-XXIX/mlbb-draft-assistant/releases/download/v1.8.0/app.apk"}]},
              {"tag_name":"v1.0.6-nodigest","draft":false,"prerelease":false,"assets":[{"name":"app.apk","size":1000,"digest":null,"browser_download_url":"https://github.com/VII-XXIX/mlbb-draft-assistant/releases/download/v1.0.6/app.apk"}]},
              {"tag_name":"v1.0.5-evil","draft":false,"prerelease":false,"assets":[{"name":"app.apk","size":1000,"digest":"sha256:$validSha","browser_download_url":"https://evil.example.com/app.apk"}]},
              {"tag_name":"v1.0.5-autoupdate","draft":false,"prerelease":false,"body":"Auto updater ready","assets":[{"name":"mlbb-draft-coach-v1.0.5-autoupdate.apk","size":2350000,"digest":"sha256:$validSha","browser_download_url":"https://github.com/VII-XXIX/mlbb-draft-assistant/releases/download/v1.0.5-autoupdate/mlbb-draft-coach-v1.0.5-autoupdate.apk"}]}
            ]
        """.trimIndent()

        val found = AppUpdater.findLatestApkRelease(json, "1.0.4-fix")
        assertNotNull(found)
        assertEquals("v1.0.5-autoupdate", found!!.tagName)
        assertEquals(validSha, found.expectedSha256)
        assertEquals(2350000L, found.sizeBytes)

        assertNull(AppUpdater.findLatestApkRelease(json, "1.0.5-autoupdate"))
    }

    @Test
    fun verifyFileSha256MatchesExactDigestAndRejectsMismatch() {
        val tmp = File.createTempFile("mlbb_upd_test", ".apk")
        try {
            val content = "mlbb-draft-coach-test-payload".toByteArray()
            tmp.writeBytes(content)
            val expected = MessageDigest.getInstance("SHA-256").digest(content).joinToString("") { "%02x".format(it) }
            assertTrue(AppUpdater.verifyFileSha256(tmp, "sha256:$expected"))
            assertFalse(AppUpdater.verifyFileSha256(tmp, "0".repeat(64)))
        } finally {
            tmp.delete()
        }
    }
}
