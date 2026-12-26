package com.androksi

import com.androksi.update.GithubUpdates
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReleaseMetadataTest {
    private fun release(): JSONObject {
        val version = "2.1.0"
        val file = "Androksi-$version.apk"
        return JSONObject().put("tag_name", "v$version").put("draft", false).put("prerelease", false)
            .put("assets", JSONArray().put(JSONObject().put("name", "SHA256SUMS.txt"))
                .put(JSONObject().put("name", file).put("state", "uploaded")
                    .put("browser_download_url", "${ProjectLinks.RELEASES}/download/v$version/$file")
                    .put("size", 2_500_000).put("digest", "sha256:" + "1".repeat(64))))
    }

    @Test fun onlyUpdatesOlderRelease() {
        assertEquals("2.1.0", GithubUpdates.parse(release(), "2.0.1")?.version)
        assertNull(GithubUpdates.parse(release(), "2.1.0"))
        assertNull(GithubUpdates.parse(release(), "2.2.0"))
    }

    @Test fun draftsPrereleasesAndUnfinishedFilesCannotBeInstalled() {
        for (flag in listOf("draft", "prerelease")) {
            assertThrows(IllegalArgumentException::class.java) {
                GithubUpdates.parse(release().put(flag, true), "2.0.0")
            }
        }
        val invalid = release()
        invalid.getJSONArray("assets").getJSONObject(1).put("state", "new")
        assertThrows(NoSuchElementException::class.java) { GithubUpdates.parse(invalid, "2.0.0") }
    }

    @Test fun linksAreTheApprovedDestinations() {
        assertEquals("https://github.com/VovanichYTV/Androksi", ProjectLinks.HOME)
        assertEquals("https://www.youtube.com/@VovanichYTV", ProjectLinks.YOUTUBE)
        assertEquals("https://t.me/VovanichYTV", ProjectLinks.TELEGRAM)
        assertEquals("https://www.twitch.tv/vovanichytv", ProjectLinks.TWITCH)
        assertEquals("https://pay.cloudtips.ru/p/3ec18ee8", ProjectLinks.CLOUD_TIPS)
        assertEquals("https://www.donationalerts.com/r/vovanichytv", ProjectLinks.DONATION_ALERTS)
    }
}
