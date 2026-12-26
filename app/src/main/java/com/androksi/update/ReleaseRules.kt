package com.androksi.update

import com.androksi.ProjectLinks
import java.net.URI
import java.security.MessageDigest

internal data class ReleaseAsset(val version: String, val size: Long, val sha: String, val url: String)

internal object ReleaseRules {
    private val format = Regex("""(?:0|[1-9]\d{0,7})(?:\.(?:0|[1-9]\d{0,7})){2}""")
    private val digest = Regex("sha256:[0-9a-f]{64}")
    private val deliveryHosts = setOf("release-assets.githubusercontent.com", "objects.githubusercontent.com",
        "github-releases.githubusercontent.com")

    fun newer(remote: String, installed: String): Boolean {
        require(format.matches(remote) && format.matches(installed))
        val r = remote.split('.').map(String::toInt)
        val i = installed.split('.').map(String::toInt)
        return r.indices.firstOrNull { r[it] != i[it] }?.let { r[it] > i[it] } ?: false
    }

    fun asset(version: String, url: String, size: Long, fingerprint: String): ReleaseAsset {
        require(format.matches(version))
        require(url == "${ProjectLinks.RELEASES}/download/v$version/Androksi-$version.apk")
        require(size in 1..96L * 1024 * 1024 && digest.matches(fingerprint))
        return ReleaseAsset(version, size, fingerprint.removePrefix("sha256:"), url)
    }

    fun safeRedirect(uri: URI): Boolean =
        uri.scheme == "https" && uri.host in deliveryHosts && uri.userInfo == null &&
            uri.port in listOf(-1, 443) && uri.fragment == null

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    fun matches(file: java.io.File, asset: ReleaseAsset): Boolean {
        if (!file.isFile || file.length() != asset.size) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val bytes = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(bytes)
                if (n < 0) break
                digest.update(bytes, 0, n)
            }
        }
        return hex(digest.digest()) == asset.sha
    }
}
