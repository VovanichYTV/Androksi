package com.androksi.update

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.FileProvider
import com.androksi.BuildConfig
import com.androksi.ProjectLinks
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URI
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject

internal class NoRelease : IOException()
internal class RetryLater : IOException()

/** Calls are explicit, unauthenticated and performed by the About screen on Dispatchers.IO. */
internal object GithubUpdates {
    private fun connect(url: String, json: Boolean) = (URL(url).openConnection() as HttpsURLConnection).apply {
        instanceFollowRedirects = false
        connectTimeout = 12_000
        readTimeout = 22_000
        useCaches = false
        setRequestProperty("Accept", if (json) "application/vnd.github+json" else "application/octet-stream")
        setRequestProperty("User-Agent", "Androksi/${BuildConfig.VERSION_NAME}")
        if (json) setRequestProperty("X-GitHub-Api-Version", "2026-03-10")
    }

    internal fun parse(json: JSONObject, installed: String): ReleaseAsset? {
        require(!json.getBoolean("draft") && !json.getBoolean("prerelease"))
        val tag = json.getString("tag_name")
        require(tag.startsWith("v"))
        val version = tag.drop(1)
        if (!ReleaseRules.newer(version, installed)) return null
        val assets = json.getJSONArray("assets")
        val item = (0 until assets.length()).map { assets.getJSONObject(it) }.single {
            it.optString("name") == "Androksi-$version.apk" && it.optString("state") == "uploaded"
        }
        return ReleaseRules.asset(version, item.getString("browser_download_url"), item.getLong("size"),
            item.getString("digest"))
    }

    fun latest(): ReleaseAsset? {
        val conn = connect(ProjectLinks.LATEST, true)
        try {
            when (conn.responseCode) {
                404 -> throw NoRelease()
                403, 429 -> throw RetryLater()
                200 -> Unit
                else -> throw IOException()
            }
            val body = ByteArrayOutputStream()
            conn.inputStream.use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    require(body.size() + n <= 1024 * 1024)
                    body.write(buffer, 0, n)
                }
            }
            return parse(JSONObject(body.toString("UTF-8")), BuildConfig.VERSION_NAME)
        } finally { conn.disconnect() }
    }

    private fun directory(context: Context) = File(context.cacheDir, "updates")
    private fun target(context: Context, release: ReleaseAsset) =
        File(directory(context), "Androksi-${release.version}.apk")

    suspend fun download(context: Context, release: ReleaseAsset, progress: (Int) -> Unit) {
        val folder = directory(context)
        check(folder.isDirectory || folder.mkdirs())
        val result = target(context, release)
        if (ReleaseRules.matches(result, release)) return
        val temporary = File.createTempFile("update-", ".part", folder)
        try {
            var url = URI(release.url)
            for (hop in 0..3) {
                currentCoroutineContext().ensureActive()
                val conn = connect(url.toString(), false)
                try {
                    when (conn.responseCode) {
                        301, 302, 303, 307, 308 -> {
                            val next = url.resolve(conn.getHeaderField("Location") ?: throw IOException())
                            require(ReleaseRules.safeRedirect(next))
                            url = next
                            continue
                        }
                        200 -> Unit
                        403, 429 -> throw RetryLater()
                        else -> throw IOException()
                    }
                    var copied = 0L
                    var percent = -1
                    conn.inputStream.use { input ->
                        temporary.outputStream().buffered().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val n = input.read(buffer)
                                if (n < 0) break
                                copied += n
                                require(copied <= release.size)
                                output.write(buffer, 0, n)
                                val current = (copied * 100 / release.size).toInt()
                                if (current != percent) { progress(current); percent = current }
                            }
                        }
                    }
                    require(ReleaseRules.matches(temporary, release))
                    check(temporary.renameTo(result))
                    return
                } finally { conn.disconnect() }
            }
            throw IOException()
        } finally { temporary.delete() }
    }

    @Suppress("DEPRECATION")
    private fun signers(info: PackageInfo): Set<String> {
        val signatures = if (Build.VERSION.SDK_INT >= 28) info.signingInfo?.apkContentsSigners else info.signatures
        return signatures.orEmpty().map { it.toCharsString() }.toSet()
    }

    /** Re-check the file after returning from the system's installation permission screen. */
    @Suppress("DEPRECATION")
    fun installer(context: Context, release: ReleaseAsset): Intent {
        val file = target(context, release)
        require(ReleaseRules.matches(file, release))
        val pm = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
            else PackageManager.GET_SIGNATURES
        val local = pm.getPackageInfo(context.packageName, flags)
        val archive = requireNotNull(pm.getPackageArchiveInfo(file.absolutePath, flags))
        val current = signers(local)
        require(archive.packageName == local.packageName && archive.versionName == release.version)
        require(ReleaseRules.newer(release.version, BuildConfig.VERSION_NAME))
        fun code(p: PackageInfo) = if (Build.VERSION.SDK_INT >= 28) p.longVersionCode else p.versionCode.toLong()
        require(code(archive) > code(local) && current.isNotEmpty() && signers(archive) == current)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", file)
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            clipData = ClipData.newRawUri("Androksi", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}
