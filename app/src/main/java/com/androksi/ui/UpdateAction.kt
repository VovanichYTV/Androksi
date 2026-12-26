package com.androksi.ui

import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import com.androksi.BuildConfig
import com.androksi.ProjectLinks
import com.androksi.R
import com.androksi.update.GithubUpdates
import com.androksi.update.NoRelease
import com.androksi.update.ReleaseAsset
import com.androksi.update.RetryLater
import kotlinx.coroutines.*
import java.io.IOException

@Composable
internal fun UpdateAction() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    var busy by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<ReleaseAsset?>(null) }
    var showPrompt by remember { mutableStateOf(false) }
    var description by remember { mutableIntStateOf(R.string.updates_desc) }
    var progress by remember { mutableIntStateOf(-1) }
    var version by remember { mutableStateOf("") }

    fun allowed() = Build.VERSION.SDK_INT < 26 || context.packageManager.canRequestPackageInstalls()

    suspend fun install(file: ReleaseAsset) {
        description = R.string.updates_verify
        progress = -1
        val intent = withContext(Dispatchers.IO) { GithubUpdates.installer(context, file) }
        if (!allowed()) {
            pending = file
            showPrompt = true
            description = R.string.updates_permission
            return
        }
        try {
            context.startActivity(intent)
            description = R.string.updates_install
        } catch (_: Exception) {
            description = R.string.updates_unavailable
        }
    }

    fun runCheck(ready: ReleaseAsset? = null) {
        if (busy) return
        busy = true
        progress = -1
        job = scope.launch {
            try {
                if (ready != null) {
                    install(ready)
                    return@launch
                }
                description = R.string.updates_check
                val release = withContext(Dispatchers.IO) { GithubUpdates.latest() }
                if (release == null) {
                    description = R.string.updates_current
                    return@launch
                }
                version = release.version
                description = R.string.updates_progress
                progress = 0
                withContext(Dispatchers.IO) {
                    GithubUpdates.download(context, release) { progress = it }
                }
                install(release)
            } catch (e: CancellationException) {
                description = R.string.updates_cancelled
                throw e
            } catch (_: NoRelease) {
                description = R.string.updates_empty
            } catch (_: RetryLater) {
                description = R.string.updates_limit
            } catch (_: IOException) {
                description = R.string.updates_offline
            } catch (_: Exception) {
                description = R.string.updates_invalid
            } finally {
                progress = -1
                busy = false
            }
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val file = pending
        pending = null
        if (file != null && allowed()) runCheck(file) else description = R.string.updates_denied
    }
    val caption = when (description) {
        R.string.updates_progress -> stringResource(description, version, progress.coerceAtLeast(0))
        R.string.updates_current -> stringResource(description, BuildConfig.VERSION_NAME)
        else -> stringResource(description)
    }
    ProjectAction(stringResource(R.string.updates_title), caption, Icons.Default.Refresh,
        enabled = !busy) { runCheck() }
    if (busy) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            if (progress >= 0) LinearProgressIndicator(progress = { progress / 100f }, modifier = Modifier.weight(1f))
            else LinearProgressIndicator(Modifier.weight(1f))
            TextButton(onClick = { job?.cancel() }) { Text(stringResource(R.string.btn_cancel)) }
        }
    } else if (description !in listOf(R.string.updates_desc, R.string.updates_current, R.string.updates_install)) {
        TextButton(onClick = { openProjectUrl(context, ProjectLinks.RELEASES) },
            modifier = Modifier.padding(start = 54.dp)) { Text(stringResource(R.string.releases_link)) }
    }
    if (showPrompt && Build.VERSION.SDK_INT >= 26) {
        fun dismiss() {
            showPrompt = false
            pending = null
            description = R.string.updates_denied
        }
        AlertDialog(onDismissRequest = ::dismiss,
            title = { Text(stringResource(R.string.updates_permission_title)) },
            text = { Text(stringResource(R.string.updates_permission)) },
            confirmButton = {
                TextButton(onClick = {
                    showPrompt = false
                    try {
                        permission.launch(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            "package:${context.packageName}".toUri()))
                    } catch (_: Exception) { dismiss() }
                }) { Text(stringResource(R.string.updates_permission_button)) }
            },
            dismissButton = { TextButton(onClick = ::dismiss) { Text(stringResource(R.string.btn_cancel)) } },
        )
    }
}
