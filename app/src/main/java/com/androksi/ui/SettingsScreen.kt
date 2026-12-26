package com.androksi.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.androksi.Prefs
import com.androksi.ProxyManager
import com.androksi.R

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    onBack: () -> Unit,
    onApplySettings: (changed: Boolean) -> Unit,
    onOpenWorkerSetup: () -> Unit = {},
    onThemeChanged: (Int) -> Unit = {},
    currentTheme: Int = 0,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val prefs = remember { Prefs(context) }

    var portText by remember { mutableStateOf(prefs.port.toString()) }
    var cfEnabled by remember { mutableStateOf(prefs.cfEnabled) }
    var cfDomains by remember { mutableStateOf(prefs.cfUserDomains) }
    var cfWorkerDomains by remember { mutableStateOf(prefs.cfWorkerDomains) }
    var verbose by remember { mutableStateOf(prefs.verbose) }
    var autoStart by remember { mutableStateOf(prefs.autoStart) }
    var allowCfFallback80 by remember { mutableStateOf(prefs.allowCfFallback80) }
    var bufferKbText by remember { mutableStateOf(prefs.bufferKb.toString()) }
    var wsPoolText by remember { mutableStateOf(prefs.wsPoolSize.toString()) }
    var maxLogMbText by remember { mutableStateOf(prefs.maxLogMb.toString()) }
    var fakeTlsDomain by remember { mutableStateOf(prefs.fakeTlsDomain) }
    var confirmRegenerate by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }

    val settingsScroll = rememberScrollState()
    var page by rememberSaveable { mutableStateOf(ProjectPage.MAIN) }
    if (page != ProjectPage.MAIN) {
        val pop = { page = if (page == ProjectPage.PRIVACY) ProjectPage.ABOUT else ProjectPage.MAIN }
        BackHandler(onBack = pop)
        ProjectScreen(page, pop) { page = it }
        return
    }

    Column(modifier = Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
        TopAppBar(
            title = { Text(stringResource(R.string.settings_title), fontWeight = FontWeight.SemiBold) },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.desc_back))
                }
            },
            colors = TopAppBarDefaults.topAppBarColors(
                containerColor = MaterialTheme.colorScheme.background
            ),
        )

        Column(
            modifier = Modifier
                .fillMaxWidth().weight(1f)
                .verticalScroll(settingsScroll)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // --- Port ---
            Card(shape = RoundedCornerShape(20.dp)) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Text(stringResource(R.string.card_port), fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = portText,
                        onValueChange = { v -> portText = v.filter { it.isDigit() }.take(5) },
                        label = { Text(stringResource(R.string.port_label)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            // --- Theme ---
            Card(shape = RoundedCornerShape(20.dp)) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Text(stringResource(R.string.card_theme), fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ThemeChoice(stringResource(R.string.theme_auto), 0, currentTheme, onThemeChanged, Modifier.weight(1f))
                        ThemeChoice(stringResource(R.string.theme_light), 1, currentTheme, onThemeChanged, Modifier.weight(1f))
                        ThemeChoice(stringResource(R.string.theme_dark), 2, currentTheme, onThemeChanged, Modifier.weight(1f))
                    }
                }
            }

            ProjectMenu { page = it }

            // --- Cloudflare fallback ---
            Card(shape = RoundedCornerShape(20.dp)) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.card_cf), fontSize = 15.sp, fontWeight = FontWeight.Medium)
                            Text(
                                stringResource(R.string.cf_desc),
                                fontSize = 12.sp, lineHeight = 17.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(checked = cfEnabled, onCheckedChange = { cfEnabled = it })
                    }
                    if (cfEnabled) {
                        SwitchRow(
                            stringResource(R.string.sw_allow_cf80),
                            stringResource(R.string.sw_allow_cf80_desc),
                            allowCfFallback80,
                        ) { allowCfFallback80 = it }
                    }
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = cfDomains,
                        onValueChange = { cfDomains = it },
                        label = { Text(stringResource(R.string.cf_domains_label)) },
                        placeholder = { Text("example.com, another.com") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = cfWorkerDomains,
                        onValueChange = { cfWorkerDomains = it },
                        label = { Text(stringResource(R.string.cf_worker_label)) },
                        placeholder = { Text("worker.example.workers.dev") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        stringResource(R.string.cf_worker_desc),
                        fontSize = 12.sp, lineHeight = 17.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = onOpenWorkerSetup,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.worker_setup_entry), fontSize = 13.sp)
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = {
                            refreshing = true
                            ProxyManager.refreshCfDomains(context) { ok ->
                                refreshing = false
                                Toast.makeText(
                                    context,
                                    if (ok) resources.getString(R.string.toast_domains_ok)
                                    else resources.getString(R.string.toast_domains_fail),
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        },
                        enabled = !refreshing,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(if (refreshing) stringResource(R.string.btn_refreshing)
                        else stringResource(R.string.btn_refresh_domains))
                    }
                }
            }

            MobileCheckCard()
            AllDcCheckCard()

            // --- Local transport settings ---
            Card(shape = RoundedCornerShape(20.dp)) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Text(stringResource(R.string.card_fake_tls), fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    Text(
                        stringResource(R.string.ftls_desc),
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = fakeTlsDomain,
                        onValueChange = { v ->
                            fakeTlsDomain = v.trim().lowercase()
                                .filter { it.isLetterOrDigit() || it == '.' || it == '-' }
                        },
                        label = { Text(stringResource(R.string.ftls_domain_label)) },
                        placeholder = { Text("www.microsoft.com") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        stringResource(R.string.ftls_hint),
                        fontSize = 12.sp, lineHeight = 17.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            // --- Advanced ---
            // --- Performance (mirrors Flowseal "Logs & performance") ---
            Card(shape = RoundedCornerShape(20.dp)) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Text(stringResource(R.string.card_perf), fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.height(8.dp))
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = bufferKbText,
                        onValueChange = { v -> bufferKbText = v.filter { it.isDigit() }.take(4) },
                        label = { Text(stringResource(R.string.f_buffer_kb)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = wsPoolText,
                        onValueChange = { v -> wsPoolText = v.filter { it.isDigit() }.take(2) },
                        label = { Text(stringResource(R.string.f_ws_pool)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = maxLogMbText,
                        onValueChange = { v -> maxLogMbText = v.filter { it.isDigit() }.take(2) },
                        label = { Text(stringResource(R.string.f_max_log_mb)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            Card(shape = RoundedCornerShape(20.dp)) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Text(stringResource(R.string.card_advanced), fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.height(8.dp))
                    SwitchRow(
                        stringResource(R.string.sw_verbose),
                        stringResource(R.string.sw_verbose_desc),
                        verbose,
                    ) { verbose = it }
                    SwitchRow(
                        stringResource(R.string.sw_autostart),
                        stringResource(R.string.sw_autostart_desc),
                        autoStart,
                    ) { autoStart = it }
                    Spacer(Modifier.height(10.dp))
                    OutlinedButton(
                        onClick = { confirmRegenerate = true },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.btn_regen))
                    }
                    Text(
                        stringResource(R.string.regen_desc),
                        fontSize = 12.sp, lineHeight = 17.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(Modifier.height(2.dp))
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            Button(
                onClick = {
                    val allNames = (cfDomains + " " + cfWorkerDomains + " " + fakeTlsDomain)
                        .split(',', ' ', ';').map(String::trim).filter(String::isNotEmpty)
                    val validator = com.androksi.core.CfDomainStore(ProxyManager.log)
                    if (portText.toIntOrNull() !in 1024..65535 || bufferKbText.toIntOrNull() !in 16..128 ||
                        wsPoolText.toIntOrNull() !in 0..4 || maxLogMbText.toIntOrNull() !in 1..50 ||
                        allNames.any { !validator.isValidDomain(it) || !it.contains('.') }) {
                        Toast.makeText(context, R.string.bad_settings, Toast.LENGTH_LONG).show()
                        return@Button
                    }
                    val newPort = portText.toInt()
                    val newBufferKb = bufferKbText.toIntOrNull() ?: prefs.bufferKb
                    val newWsPool = wsPoolText.toIntOrNull() ?: prefs.wsPoolSize
                    val newMaxLogMb = maxLogMbText.toIntOrNull() ?: prefs.maxLogMb
                    val changed = newPort != prefs.port ||
                        cfEnabled != prefs.cfEnabled ||
                        cfDomains != prefs.cfUserDomains ||
                        cfWorkerDomains != prefs.cfWorkerDomains ||
                        verbose != prefs.verbose ||
                        autoStart != prefs.autoStart ||
                        allowCfFallback80 != prefs.allowCfFallback80 ||
                        fakeTlsDomain != prefs.fakeTlsDomain ||
                        newBufferKb != prefs.bufferKb ||
                        newWsPool != prefs.wsPoolSize ||
                        newMaxLogMb != prefs.maxLogMb

                    prefs.port = newPort
                    prefs.cfEnabled = cfEnabled
                    prefs.cfUserDomains = cfDomains
                    prefs.cfWorkerDomains = cfWorkerDomains
                    prefs.verbose = verbose
                    prefs.autoStart = autoStart
                    prefs.allowCfFallback80 = allowCfFallback80
                    prefs.fakeTlsDomain = fakeTlsDomain
                    prefs.bufferKb = newBufferKb
                    prefs.wsPoolSize = newWsPool
                    prefs.maxLogMb = newMaxLogMb

                    onApplySettings(changed)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp),
                shape = RoundedCornerShape(14.dp),
            ) {
                Text(stringResource(R.string.btn_save), fontSize = 15.sp, fontWeight = FontWeight.Medium)
            }

            Spacer(Modifier.height(8.dp))
        }
    }

    if (confirmRegenerate) {
        AlertDialog(
            onDismissRequest = { confirmRegenerate = false },
            title = { Text(stringResource(R.string.dlg_regen_title)) },
            text = { Text(stringResource(R.string.dlg_regen_text)) },
            confirmButton = {
                TextButton(onClick = {
                    ProxyManager.regenerateSecret(context)
                    confirmRegenerate = false
                    onApplySettings(true)
                }) { Text(stringResource(R.string.btn_regen_yes)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmRegenerate = false }) { Text(stringResource(R.string.btn_cancel)) }
            },
        )
    }
}

@Composable
private fun ThemeChoice(
    label: String,
    value: Int,
    current: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val selected = current == value
    if (selected) {
        Button(onClick = { onSelect(value) }, modifier = modifier, contentPadding = PaddingValues(horizontal = 4.dp)) {
            Text(label, fontSize = 13.sp, maxLines = 1)
        }
    } else {
        OutlinedButton(onClick = { onSelect(value) }, modifier = modifier, contentPadding = PaddingValues(horizontal = 4.dp)) {
            Text(label, fontSize = 13.sp, maxLines = 1)
        }
    }
}

@Composable
private fun SwitchRow(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, fontSize = 14.sp)
            Text(subtitle, fontSize = 12.sp, lineHeight = 17.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}