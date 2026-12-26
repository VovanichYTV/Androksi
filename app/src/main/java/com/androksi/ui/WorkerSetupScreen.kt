package com.androksi.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.imePadding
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.material3.OutlinedSecureTextField
import com.androksi.core.CfDomainStore
import com.androksi.ProxyManager
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.androksi.Prefs
import com.androksi.R
import com.androksi.core.CloudflareWorkerApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "Свой Cloudflare Worker" wizard.
 *
 * Primary path: the user pastes a scoped Cloudflare API token and the app
 * deploys the relay Worker automatically. Fallback: step-by-step manual
 * instructions with a copyable Worker code and a domain field.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkerSetupScreen(
    onBack: () -> Unit,
    onSaved: () -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val prefs = remember { Prefs(context) }
    val scope = rememberCoroutineScope()

    val token = remember { TextFieldState() }
    var manualDomain by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf<String?>(null) }
    var statusIsError by remember { mutableStateOf(false) }
    var subdomainMissing by remember { mutableStateOf(false) }
    var guideExpanded by remember { mutableStateOf(false) }
    var deployedUrl by remember { mutableStateOf(prefs.cfWorkerDomains.substringBefore(',').trim().ifBlank { null }) }

    var accounts by remember { mutableStateOf<List<CloudflareWorkerApi.Account>>(emptyList()) }
    var selection by remember { mutableStateOf<CompletableDeferred<CloudflareWorkerApi.Account?>?>(null) }

    if (selection != null) {
        AlertDialog(
            onDismissRequest = { selection?.complete(null) },
            title = { Text(stringResource(R.string.worker_choose_account)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(stringResource(R.string.worker_confirm_publish))
                    accounts.forEach { account ->
                        TextButton(onClick = { selection?.complete(account) }, modifier = Modifier.fillMaxWidth()) {
                            Text(account.name.ifBlank { account.id.takeLast(6) })
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { selection?.complete(null) }) { Text(stringResource(R.string.btn_cancel)) }
            },
        )
    }

    fun saveWorkerDomain(domain: String) {
        prefs.cfWorkerDomains = domain
        onSaved()
    }

    Column(modifier = Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
        TopAppBar(
            title = { Text(stringResource(R.string.worker_title), fontWeight = FontWeight.SemiBold) },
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
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            // --- Intro ---
            Card(shape = RoundedCornerShape(20.dp)) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Text(stringResource(R.string.worker_intro_title), fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.height(6.dp))
                    Text(stringResource(R.string.worker_intro_text), fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            // --- Auto deploy ---
            Card(shape = RoundedCornerShape(20.dp)) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Text(stringResource(R.string.worker_auto_title), fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.height(6.dp))
                    Text(stringResource(R.string.worker_auto_hint), fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(12.dp))

                    OutlinedButton(
                        onClick = { openProjectUrl(context, "https://dash.cloudflare.com/profile/api-tokens") },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.worker_btn_get_token), fontSize = 13.sp)
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(stringResource(R.string.worker_token_perm), fontSize = 12.sp, lineHeight = 17.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(12.dp))

                    OutlinedSecureTextField(
                        state = token,
                        enabled = !busy,
                        label = { Text(stringResource(R.string.worker_token_label)) },
                        textObfuscationMode = TextObfuscationMode.Hidden,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(12.dp))

                    Button(
                        onClick = {
                            if (token.text.isBlank() || busy) return@Button
                            val apiToken = token.text.toString().trim()
                            token.edit { replace(0, length, "") }
                            busy = true
                            statusText = null
                            subdomainMissing = false
                            scope.launch {
                                val result = runCatching {
                                    val available = withContext(Dispatchers.IO) { CloudflareWorkerApi.accounts(apiToken) }
                                    val acc = run {
                                        val answer = CompletableDeferred<CloudflareWorkerApi.Account?>()
                                        accounts = available
                                        selection = answer
                                        try { answer.await() } finally { selection = null; accounts = emptyList() }
                                    }
                                    if (acc == null) {
                                        busy = false
                                        return@launch
                                    }
                                    withContext(Dispatchers.IO) {
                                        val sub = CloudflareWorkerApi.ensureSubdomain(apiToken, acc.id)
                                        CloudflareWorkerApi.deployWorker(apiToken, acc.id, sub)
                                    }
                                }
                                busy = false
                                result.onSuccess { url ->
                                    val domain = url.removePrefix("https://").removeSuffix("/")
                                    deployedUrl = domain
                                    saveWorkerDomain(domain)
                                    statusIsError = false
                                    statusText = resources.getString(R.string.worker_success, domain)
                                }.onFailure { e ->
                                    statusIsError = true
                                    subdomainMissing =
                                        e is CloudflareWorkerApi.SubdomainMissingException
                                    statusText = resources.getString(R.string.worker_err, e.message ?: "?")
                                }
                            }
                        },
                        enabled = !busy && token.text.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        if (busy) {
                            CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary)
                            Spacer(Modifier.width(10.dp))
                            Text(stringResource(R.string.worker_deploying), fontSize = 14.sp)
                        } else {
                            Text(stringResource(R.string.worker_btn_deploy), fontSize = 14.sp)
                        }
                    }

                    statusText?.let { st ->
                        Spacer(Modifier.height(10.dp))
                        Text(st, fontSize = 12.sp,
                            color = if (statusIsError) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.primary)
                    }
                    if (subdomainMissing) {
                        Spacer(Modifier.height(10.dp))
                        OutlinedButton(
                            onClick = {
                                openProjectUrl(context, "https://dash.cloudflare.com/workers/pages")
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.worker_open_workers_pages), fontSize = 13.sp)
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(stringResource(R.string.worker_token_privacy), fontSize = 12.sp, lineHeight = 17.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            // --- Token creation guide (expandable) ---
            Card(shape = RoundedCornerShape(20.dp)) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            stringResource(R.string.worker_guide_title),
                            fontSize = 15.sp, fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = { guideExpanded = !guideExpanded }) {
                            Text(
                                if (guideExpanded) stringResource(R.string.worker_guide_collapse)
                                else stringResource(R.string.worker_guide_expand),
                                fontSize = 12.sp,
                            )
                        }
                    }
                    if (guideExpanded) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            stringResource(R.string.worker_guide_steps),
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            // --- Manual fallback ---
            Card(shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
                )) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Text(stringResource(R.string.worker_manual_title), fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.height(6.dp))
                    Text(stringResource(R.string.worker_manual_steps), fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(12.dp))

                    OutlinedButton(
                        onClick = {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("worker.js", CloudflareWorkerApi.WORKER_CODE))
                            Toast.makeText(context, resources.getString(R.string.worker_code_copied),
                                Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.worker_btn_copy_code), fontSize = 13.sp)
                    }
                    Spacer(Modifier.height(12.dp))

                    OutlinedTextField(
                        value = manualDomain,
                        onValueChange = { manualDomain = it.trim() },
                        label = { Text(stringResource(R.string.worker_domain_label)) },
                        placeholder = { Text("androksi-relay.username.workers.dev") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(12.dp))

                    Button(
                        onClick = {
                            val d = manualDomain.removePrefix("https://").removeSuffix("/").trim()
                            if (!d.contains('.') || !CfDomainStore(ProxyManager.log).isValidDomain(d)) {
                                Toast.makeText(context, R.string.bad_settings, Toast.LENGTH_LONG).show()
                                return@Button
                            }
                            saveWorkerDomain(d)
                            deployedUrl = d
                            statusIsError = false
                            statusText = resources.getString(R.string.worker_success, d)
                        },
                        enabled = !busy && manualDomain.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(stringResource(R.string.worker_btn_save_domain), fontSize = 14.sp)
                    }
                }
            }

            deployedUrl?.let { d ->
                Text(stringResource(R.string.worker_current, d), fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontFamily = FontFamily.Monospace)
            }

            Spacer(Modifier.height(8.dp))
        }
    }
}
