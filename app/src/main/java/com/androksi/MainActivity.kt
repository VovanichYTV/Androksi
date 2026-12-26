package com.androksi

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.net.toUri
import androidx.compose.runtime.mutableIntStateOf
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.SideEffect
import androidx.core.view.WindowCompat
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import com.androksi.ui.HomeScreen
import com.androksi.ui.SettingsScreen
import com.androksi.ui.WorkerSetupScreen
import com.androksi.ui.theme.AndroksiTheme

class MainActivity : ComponentActivity() {

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* optional */ }

    override fun onStart() {
        super.onStart()
        ProxyManager.visible = true
        // Some launchers terminate even foreground services during cleanup.
        // Resume only from a visible activity. An explicit Stop clears the flag.
        val current = ProxyManager.state.value
        if (!current.running && !current.busy && current.lastError == null &&
            !ProxyManager.isRunning() && Prefs(this).shouldResume()) {
            runCatching { ProxyService.start(applicationContext) }
                .onSuccess { ProxyManager.log.i("Восстановление прерванного сеанса") }
        }
    }

    override fun onStop() {
        ProxyManager.visible = false
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        ProxyManager.wireLogListener()
        ProxyManager.syncFromPrefs(this)

        setContent {
            val state by ProxyManager.state.collectAsState()
            val logs by ProxyManager.logs.collectAsState()
            val showSettings = remember { mutableStateOf(false) }
            val showWorkerSetup = remember { mutableStateOf(false) }
            val themeMode = remember { mutableIntStateOf(Prefs(this).theme) }

            BackHandler(enabled = showWorkerSetup.value || showSettings.value) {
                if (showWorkerSetup.value) showWorkerSetup.value = false else showSettings.value = false
            }
            val dark = when (themeMode.intValue) {
                1 -> false
                2 -> true
                else -> isSystemInDarkTheme()
            }
            SideEffect {
                val bars = WindowCompat.getInsetsController(window, window.decorView)
                bars.isAppearanceLightStatusBars = !dark
                if (Build.VERSION.SDK_INT >= 26) bars.isAppearanceLightNavigationBars = !dark
            }
            AndroksiTheme(darkTheme = dark) {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    if (showWorkerSetup.value) {
                        WorkerSetupScreen(
                            onBack = { showWorkerSetup.value = false },
                            onSaved = { onWorkerSaved() },
                        )
                    } else if (showSettings.value) {
                        SettingsScreen(
                            onBack = { showSettings.value = false },
                            onApplySettings = { changed -> onSettingsApplied(changed); showSettings.value = false },
                            onOpenWorkerSetup = { showWorkerSetup.value = true },
                            currentTheme = themeMode.intValue,
                            onThemeChanged = { mode ->
                                Prefs(this).theme = mode
                                themeMode.intValue = mode
                            },
                        )
                    } else {
                        HomeScreen(
                            state = state,
                            logs = logs,
                            onToggleProxy = { toggleProxy() },
                            onApplyInTelegram = { applyInTelegram() },
                            onCopyLink = { copyToClipboard("Ссылка", ProxyManager.proxyLink(this)) },
                            onCopySecret = { copyToClipboard("Секрет", state.secretHex) },
                            onCheck = ProxyManager::recheck,
                            onOpenSettings = { showSettings.value = true },
                        )
                    }
                }
            }
        }
    }

    private fun toggleProxy() {
        // Route through the service: it performs start/stop on a background
        // worker so the main thread is never blocked (ANR fix).
        if (ProxyManager.isRunning()) {
            ProxyService.stop(applicationContext)
        } else {
            ProxyService.start(applicationContext)
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun onSettingsApplied(changed: Boolean) {
        ProxyManager.syncFromPrefs(this)
        if (changed && ProxyManager.isRunning()) {
            // Restart via the service (async on the background worker).
            ProxyService.start(applicationContext)
            toast(getString(R.string.toast_restart_ok))
        } else {
            toast(getString(R.string.toast_settings_saved))
        }
    }

    private fun onWorkerSaved() {
        // A Worker domain was saved; restart the proxy so it starts using it.
        ProxyManager.syncFromPrefs(this)
        if (ProxyManager.isRunning()) {
            ProxyService.start(applicationContext)
            toast(getString(R.string.toast_restart_ok))
        }
    }

    private fun applyInTelegram() {
        val link = ProxyManager.proxyLink(applicationContext)
        val candidates = TELEGRAM_PACKAGES.mapNotNull { pkg ->
            Intent(Intent.ACTION_VIEW, link.toUri()).setPackage(pkg)
                .takeIf { it.resolveActivity(packageManager) != null }
        }
        if (candidates.isEmpty()) {
            toast(getString(R.string.toast_tg_missing))
            return
        }
        try {
            val intent = if (candidates.size == 1) candidates.first() else
                Intent.createChooser(candidates.first(), getString(R.string.btn_apply_tg)).apply {
                    putExtra(Intent.EXTRA_INITIAL_INTENTS, candidates.drop(1).toTypedArray())
                }
            startActivity(intent)
        } catch (_: Exception) {
            toast(getString(R.string.toast_tg_missing))
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        if (text.isBlank()) {
            toast(getString(R.string.toast_nothing_copy))
            return
        }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = ClipData.newPlainText(label, text)
        clip.description.extras = android.os.PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
        cm.setPrimaryClip(clip)
        toast(getString(R.string.toast_copied, label))
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private val TELEGRAM_PACKAGES = listOf(
            "org.telegram.messenger",
            "org.telegram.messenger.web",
            "org.telegram.messenger.beta",
            "com.radolyn.ayugram",
            "com.exteragram.messenger",
            "org.telegram.plus",
            "tw.nekomimi.nekogram",
            "org.forkclient.messenger.beta",
            "org.thunderdog.challegram",
        )
    }
}