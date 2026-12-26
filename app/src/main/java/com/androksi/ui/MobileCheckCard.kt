package com.androksi.ui

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.androksi.Prefs
import com.androksi.ProxyManager
import com.androksi.R
import com.androksi.core.*
import kotlinx.coroutines.*
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

@Composable
internal fun MobileCheckCard() {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf("") }
    Card(shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.cell_title), fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Text(stringResource(R.string.cell_desc), fontSize = 13.sp, lineHeight = 18.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (checking) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (result.isNotEmpty()) Text(result, fontSize = 13.sp, lineHeight = 19.sp)
            OutlinedButton(modifier = Modifier.fillMaxWidth(), enabled = !checking, onClick = {
                checking = true
                result = ""
                scope.launch {
                    try {
                        result = withContext(Dispatchers.IO) { mobileReport(context) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        result = context.getString(R.string.cell_unavailable)
                    } finally { checking = false }
                }
            }) { Text(stringResource(R.string.cell_label)) }
        }
    }
}

// This is an explicit one-shot snapshot, not a way to monitor network changes.
// Never request activation of a SIM or change the default network for other sockets.
@Suppress("DEPRECATION")
private suspend fun mobileReport(context: Context): String = coroutineScope {
    val manager = context.getSystemService(ConnectivityManager::class.java)!!
    val mobile = manager.allNetworks.firstOrNull {
        val c = manager.getNetworkCapabilities(it)
        c?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true &&
            c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
    } ?: return@coroutineScope context.getString(R.string.cell_unavailable)

    val prefs = Prefs(context)
    val config = ProxyManager.configuration(prefs, generateSecretHex())
    val log = ProxyLog()
    val store = CfDomainStore(log).apply {
        userDomains = config.cfUserDomains
        prefs.cfDomainsCache?.lines()?.let(::loadCached)
    }
    val io = Dispatchers.IO.limitedParallelism(8)
    val control = async(io) {
        if (!config.cfEnabled) return@async ""
        val start = System.nanoTime()
        val value = try {
            val url = java.net.URL(CfDomainStore.DOMAINS_URL)
            val conn = mobile.openConnection(url) as java.net.HttpURLConnection
            try {
                conn.requestMethod = "HEAD"
                conn.useCaches = false
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 4000
                conn.readTimeout = 4000
                val response = conn.responseCode
                if (response == 200) context.getString(R.string.delay_ms, (System.nanoTime() - start) / 1_000_000L)
                else "HTTP $response"
            } finally { conn.disconnect() }
        } catch (_: Exception) { context.getString(R.string.cell_failed) }
        "GitHub  ·  $value\n\n"
    }
    RoutePlanner(config, store, ProxyStats(), log).use { planner ->
        val routes = listOf(Target(2, false), Target(4, true)).map { target ->
            async {
                val options = planner.candidates(target, refresh = true)
                val (fallback, normal) = options.partition { it.plainRelay }
                suspend fun runChecks(routes: List<Route>) = routes.map { route ->
                    async(io) { probe(context, mobile, route, target.signed) }
                }.awaitAll()
                val primary = runChecks(normal)
                val checks = if (primary.none { it.ms != null }) primary + runChecks(fallback) else primary
                val best = checks.filter { it.ms != null }.minByOrNull { it.ms!! }
                val status = if (best != null) {
                    "${best.label} · " + context.getString(R.string.delay_ms, best.ms)
                } else {
                    context.getString(R.string.cell_failed) + "\n" +
                        checks.groupBy { it.label }.entries.joinToString(" · ") { (label, items) ->
                            label + " " + items.map { it.error }.distinct().joinToString("/")
                        }
                }
                "DC${target.dc}  ·  $status"
            }
        }.awaitAll().joinToString("\n\n")
        control.await() + routes
    }
}

private data class ProbeResult(val label: String, val ms: Long? = null, val error: String = "")

private fun probe(context: Context, mobile: Network, route: Route, dc: Int): ProbeResult {
    val label = when {
        route.via == Via.TCP -> "TCP"
        route.port != 443 -> "${route.via.title} ${route.port}"
        else -> route.via.title
    }
    val start = System.nanoTime()
    var connected = false
    var socket: java.net.Socket? = null
    return try {
        val address = mobile.getByName(route.host).hostAddress ?: throw UnknownHostException()
        mobile.socketFactory.createSocket().use { bound ->
            socket = bound
            // Changing the destination address must not change SNI or the Host header.
            route.copy(host = address).dial(bound, 4000).use { up ->
                connected = true
                up.timeout(2600)
                TelegramProbe.run(dc, up::send, up::read)
            }
        }
        ProbeResult(label, (System.nanoTime() - start) / 1_000_000L)
    } catch (e: Exception) {
        val error = when (e) {
            is UnknownHostException -> "DNS"
            is SSLException -> "TLS"
            is SocketTimeoutException -> when {
                connected -> "MTProto"
                socket?.isConnected == true -> "TLS/WS"
                else -> context.getString(R.string.cell_timeout)
            }
            is WsHandshakeException -> "HTTP ${e.status}"
            else -> context.getString(if (connected) R.string.cell_response else R.string.cell_other)
        }
        ProbeResult(label, error = error)
    }
}

@Composable
internal fun AllDcCheckCard() {
    val context = LocalContext.current.applicationContext
    val resources = context.resources
    val scope = rememberCoroutineScope()
    var checking by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<List<String>>(emptyList()) }
    var progress by remember { mutableIntStateOf(0) }
    Card(shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.full_title), fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Text(stringResource(R.string.full_desc), fontSize = 13.sp, lineHeight = 18.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (checking) LinearProgressIndicator(progress = { progress / 5f }, modifier = Modifier.fillMaxWidth())
            if (results.isNotEmpty()) Text(results.joinToString("\n"), fontSize = 13.sp, lineHeight = 21.sp)
            OutlinedButton(modifier = Modifier.fillMaxWidth(), enabled = !checking, onClick = {
                checking = true
                progress = 0
                results = emptyList()
                scope.launch {
                    try {
                        val prefs = Prefs(context)
                        val config = ProxyManager.configuration(prefs, generateSecretHex())
                        val cache = prefs.cfDomainsCache?.lines().orEmpty()
                        withContext(Dispatchers.IO) {
                            ConnectionCheck(config, cache).use { check ->
                                for (dc in 1..5) {
                                    ensureActive()
                                    val msg = async { check.run(dc) }
                                    val media = async { check.run(-dc) }
                                    fun value(r: PathCheck?) = if (r == null) resources.getString(R.string.cell_failed)
                                        else r.via + " " + resources.getString(R.string.delay_ms, r.ms)
                                    val row = "DC$dc  ·  " + value(msg.await()) + "  /  " + value(media.await())
                                    withContext(Dispatchers.Main) {
                                        results = results + row
                                        progress = dc
                                    }
                                }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        results = results + resources.getString(R.string.cell_failed)
                    } finally { checking = false }
                }
            }) { Text(stringResource(R.string.full_label)) }
        }
    }
}
