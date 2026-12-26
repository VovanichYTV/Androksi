package com.androksi.update

import com.androksi.ProjectLinks
import java.io.File
import java.net.URI
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class ReleaseRulesTest {
    private val url = "https://github.com/VovanichYTV/Androksi/releases/download/v2.10.0/Androksi-2.10.0.apk"
    private val digest = "sha256:" + "f".repeat(64)

    @Test fun comparesNumericComponentsAndRejectsDowngrades() {
        assertTrue(ReleaseRules.newer("2.10.0", "2.9.9"))
        assertTrue(ReleaseRules.newer("3.0.0", "2.99.99"))
        assertFalse(ReleaseRules.newer("2.1.0", "2.1.0"))
        assertFalse(ReleaseRules.newer("2.0.99", "2.1.0"))
        assertFalse(ReleaseRules.newer("1.99.9", "2.0.0"))
    }

    @Test fun onlyStableVersionNames() {
        for (invalid in listOf("2.2.0-beta", "03.0.0", "2.0", "../4.0.0", "3.-1.0", "4.1.0/")) {
            assertThrows(IllegalArgumentException::class.java) { ReleaseRules.newer(invalid, "2.1.0") }
        }
    }

    @Test fun onlyOfficialDownloadForTheExactTag() {
        assertEquals(url, ReleaseRules.asset("2.10.0", url, 3400021, digest).url)
        for (source in listOf(url.replace("https:", "http:"), url.replace("VovanichYTV","fork"),
            url.replace("github.com", "github.com.example.org"), url.replace("v2.10", "v2.1"), "$url?other")) {
            assertThrows(IllegalArgumentException::class.java) { ReleaseRules.asset("2.10.0", source, 10, digest) }
        }
        assertEquals("https://api.github.com/repos/VovanichYTV/Androksi/releases/latest", ProjectLinks.LATEST)
    }

    @Test fun onlyTrustedHttpsAssetHosts() {
        assertTrue(ReleaseRules.safeRedirect(URI("https://release-assets.githubusercontent.com/path?token=sample")))
        for (unsafe in listOf("https://objects.githubusercontent.com.evil.example/path",
            "http://objects.githubusercontent.com/file", "file:///data/local",
            "https://user@release-assets.githubusercontent.com/path", "https://objects.githubusercontent.com:404/foo")) {
            assertFalse(ReleaseRules.safeRedirect(URI(unsafe)))
        }
    }

    @Test fun sizeAndDigestRequired() {
        for (n in listOf(0L, -1, 200_000_000)) {
            assertThrows(IllegalArgumentException::class.java) { ReleaseRules.asset("2.10.0", url, n, digest) }
        }
        for (invalid in listOf("sha1:abc", "", "sha256:" + "z".repeat(64))) {
            assertThrows(IllegalArgumentException::class.java) { ReleaseRules.asset("2.10.0", url, 192, invalid) }
        }
    }

    @Test fun downloadedFileMustMatchBothChecks() {
        val temp = File.createTempFile("update-test", ".data")
        try {
            val original = ByteArray(170_000) { it.toByte() }
            val hash = ReleaseRules.hex(MessageDigest.getInstance("SHA-256").digest(original))
            val asset = ReleaseRules.asset("2.10.0", url, original.size.toLong(), "sha256:$hash")
            temp.writeBytes(original)
            assertTrue(ReleaseRules.matches(temp, asset))
            temp.writeBytes(original.copyOf(10))
            assertFalse(ReleaseRules.matches(temp, asset))
            original[456]++
            temp.writeBytes(original)
            assertFalse(ReleaseRules.matches(temp, asset))
        } finally { temp.delete() }
    }
}
