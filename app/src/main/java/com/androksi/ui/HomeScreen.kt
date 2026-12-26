package com.androksi.ui

import android.content.Intent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.androksi.ProxyManager.UiState
import com.androksi.R
import com.androksi.core.LogEntry
import com.androksi.core.PathCheck
import java.text.SimpleDateFormat
import java.util.Date
import androidx.compose.ui.platform.LocalConfiguration

@Composable
fun HomeScreen(
    state: UiState,
    logs: List<LogEntry>,
    onToggleProxy: () -> Unit,
    onApplyInTelegram: () -> Unit,
    onCopyLink: () -> Unit,
    onCopySecret: () -> Unit,
    onCheck: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val enabled = state.running && state.secretHex.isNotEmpty()
    val heading = stringResource(R.string.app_name)
    Column(Modifier.fillMaxSize().safeDrawingPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(
            Modifier.widthIn(max = 600.dp).fillMaxWidth().padding(start = 20.dp, end = 12.dp).height(72.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Image(painterResource(R.drawable.ic_mark), null, Modifier.size(34.dp))
            Spacer(Modifier.width(10.dp))
            Text(heading, fontWeight = FontWeight.Bold, fontSize = 23.sp, letterSpacing = (-0.65).sp)
            Spacer(Modifier.weight(1f))
            IconButton(onClick = onOpenSettings) {
                Icon(Icons.Default.Settings, stringResource(R.string.desc_settings), tint = colors.onSurfaceVariant)
            }
        }
        Column(
            Modifier.widthIn(max = 600.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Dashboard(state, onToggleProxy)
            state.lastError?.let {
                Surface(color = colors.errorContainer, shape = RoundedCornerShape(18.dp), onClick = onOpenSettings) {
                    Text(it, Modifier.fillMaxWidth().padding(16.dp), color = colors.onErrorContainer, fontSize = 14.sp)
                }
            }
            Button(
                onClick = if (enabled) onApplyInTelegram else onToggleProxy,
                enabled = !state.busy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 54.dp),
                shape = RoundedCornerShape(17.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1465DA), contentColor = Color.White),
            ) {
                if (state.busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                else if (enabled) Icon(painterResource(R.drawable.ic_plane), null, Modifier.size(23.dp))
                else Icon(Icons.Default.PlayArrow, null, Modifier.size(23.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(if (enabled) R.string.btn_apply_tg else R.string.btn_start_proxy),
                    fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            }
            if (state.responding == 0) Text(
                stringResource(when {
                    !state.running -> R.string.hint_start
                    !state.online -> R.string.hint_offline
                    state.checked && state.chatCheck == null && state.mediaCheck == null -> R.string.hint_failed
                    else -> R.string.conn_hint
                }), Modifier.padding(horizontal = 5.dp), color = colors.onSurfaceVariant, fontSize = 13.sp, lineHeight = 18.sp,
            )
            Panel {
                Row(Modifier.fillMaxWidth().padding(start = 17.dp, end = 5.dp).heightIn(min = 52.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.check_title), fontWeight = FontWeight.SemiBold,
                        fontSize = 16.sp, modifier = Modifier.weight(1f))
                    TextButton(onClick = onCheck, enabled = state.running && !state.checking && state.online) {
                        if (state.checking) CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        else Icon(Icons.Default.Refresh, null, Modifier.size(17.dp))
                        Spacer(Modifier.width(5.dp))
                        Text(stringResource(R.string.check_now), fontSize = 13.sp)
                    }
                }
                CheckRow(false, state.chatCheck, state)
                HorizontalDivider(Modifier.padding(start = 66.dp, end = 17.dp), color = colors.outlineVariant)
                CheckRow(true, state.mediaCheck, state)
                Spacer(Modifier.height(6.dp))
            }
            Panel {
                var details by remember { mutableStateOf(false) }
                var journal by remember { mutableStateOf(false) }
                ExpandRow(Icons.Default.Info, stringResource(R.string.conn_title), "127.0.0.1:${state.port}", details) { details = !details }
                if (details) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CopyButton(R.string.btn_link, Modifier.weight(1f), enabled, onCopyLink)
                        CopyButton(R.string.btn_secret, Modifier.weight(1f), enabled, onCopySecret)
                    }
                    Text(stringResource(R.string.private_hint), Modifier.padding(horizontal = 16.dp, vertical = 9.dp),
                        fontSize = 13.sp, lineHeight = 18.sp, color = colors.onSurfaceVariant)
                }
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = colors.outlineVariant)
                ExpandRow(Icons.AutoMirrored.Filled.List, stringResource(R.string.logs_title), null, journal) { journal = !journal }
                if (journal) Journal(logs)
            }
        }
    }
}

@Composable
private fun Panel(content: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp), color = MaterialTheme.colorScheme.surface) {
        Column(content = content)
    }
}

@Composable
private fun Dashboard(state: UiState, toggle: () -> Unit) {
    val active = state.responding > 0
    val failed = state.running && !active && (!state.online || state.checked &&
        state.chatCheck == null && state.mediaCheck == null)
    val color = when {
        failed -> Color(0xFFFFC782)
        active -> Color(0xFF65F2CC)
        state.running -> Color(0xFF8FD9FF)
        else -> Color(0xFFC6D9F9)
    }
    val status = when {
        !state.running -> R.string.status_stopped
        !state.online -> R.string.status_offline
        active -> R.string.status_connected
        state.checking -> R.string.status_checking
        failed -> R.string.status_failed
        state.checked && (state.chatCheck == null || state.mediaCheck == null) -> R.string.status_partial
        else -> R.string.status_ready
    }
    val toggleLabel = stringResource(if (state.running) R.string.btn_stop else R.string.btn_start_proxy)
    val soft = Color(0xFFC7DBF6)
    val bg = if (active) listOf(Color(0xFF0C2548), Color(0xFF0A4F69), Color(0xFF08796F))
        else listOf(Color(0xFF102749), Color(0xFF123866), Color(0xFF1754A2))
    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(26.dp)).background(Brush.linearGradient(bg))) {
        Canvas(Modifier.matchParentSize()) {
            val center = Offset(size.width - 56.dp.toPx(), 58.dp.toPx())
            for (i in 0..5) {
                drawCircle(color.copy(alpha = 0.19f - i * 0.026f), (40 + 14 * i).dp.toPx(), center, style = Stroke(1.dp.toPx()))
            }
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
            Row(Modifier.heightIn(min = 116.dp).padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(7.dp).background(color, CircleShape))
                        Spacer(Modifier.width(7.dp))
                        Text("MTProto", color = soft, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    }
                    Text(stringResource(status), fontSize = 22.sp, lineHeight = 26.sp,
                        letterSpacing = (-0.5).sp, fontWeight = FontWeight.Bold, color = Color.White,
                        modifier = Modifier.padding(vertical = 4.dp))
                    val caption = when {
                        active -> stringResource(R.string.active_count, state.responding)
                        !state.running -> stringResource(R.string.local_only)
                        else -> "127.0.0.1:${state.port}"
                    }
                    Text(caption, fontSize = 13.sp, color = soft, lineHeight = 17.sp)
                }
                Box(
                    Modifier.size(72.dp).clip(CircleShape)
                        .background(if (state.running) color else Color.White.copy(0.14f))
                        .clickable(!state.busy, onClickLabel = toggleLabel, role = Role.Button, onClick = toggle),
                    contentAlignment = Alignment.Center,
                ) {
                    if (state.busy) CircularProgressIndicator(Modifier.size(26.dp), color = Color.White)
                    else Canvas(Modifier.size(34.dp)) {
                        val paint = if (state.running) Color(0xFF113152) else Color.White
                        val w = 3.dp.toPx()
                        val r = size.width * 0.37f
                        drawArc(paint, -54f, 288f, false, Offset(center.x - r, center.y - r + 1.dp.toPx()),
                            Size(r * 2, r * 2), style = Stroke(w, cap = StrokeCap.Round))
                        drawLine(paint, Offset(center.x, 3.dp.toPx()), Offset(center.x, center.y), w, StrokeCap.Round)
                    }
                }
            }
            HorizontalDivider(color = Color.White.copy(0.16f))
            Row(Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 18.dp)) {
                Rate(Modifier.weight(1f), "↓", R.string.download, state.downRate, state.down, Color(0xFF72EBD5))
                Rate(Modifier.weight(1f), "↑", R.string.upload, state.upRate, state.up, Color(0xFF99CEFF))
            }
        }
    }
}

@Composable
private fun Rate(modifier: Modifier, arrow: String, label: Int, speed: Long, total: Long, accent: Color) {
    val soft = Color(0xFFC7DBF6)
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(arrow, color = accent, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            Text(stringResource(label), Modifier.padding(start = 5.dp), color = soft, fontSize = 13.sp)
        }
        Text(formatAmount(speed) + stringResource(R.string.per_sec), fontSize = 18.sp, color = Color.White,
            fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(vertical = 1.dp))
        Text(stringResource(R.string.total_bytes, formatAmount(total)), fontSize = 12.sp, color = soft)
    }
}

@Composable
private fun formatAmount(bytes: Long): String {
    val units = stringResource(R.string.units).split("|")
    var value = bytes.toDouble()
    var i = 0
    while (value >= 1024 && i < units.lastIndex) { value /= 1024; i++ }
    val number = if (i == 0 || value >= 100) value.toLong().toString() else String.format(LocalConfiguration.current.locales[0], "%.1f", value)
    return "$number ${units[i]}"
}

@Composable
private fun CheckRow(media: Boolean, check: PathCheck?, state: UiState) {
    val c = MaterialTheme.colorScheme
    val valid = check != null && state.online
    val tint = when {
        valid -> c.tertiary
        state.checked -> c.error
        else -> c.onSurfaceVariant
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 17.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(37.dp).background(c.primaryContainer, RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) {
            Icon(if (media) Icons.Default.PlayArrow else Icons.Default.Email, null, Modifier.size(20.dp), tint = c.primary)
        }
        Column(Modifier.weight(1f).padding(horizontal = 11.dp)) {
            Text(stringResource(if (media) R.string.media else R.string.messages), fontSize = 15.sp, fontWeight = FontWeight.Medium)
            val dc = if (media) "DC4" else "DC2"
            Text(if (valid) "$dc  ·  ${check.via}" else dc, color = c.onSurfaceVariant, fontSize = 12.sp)
        }
        val value = when {
            valid -> stringResource(R.string.delay_ms, check.ms)
            state.checking -> "…"
            state.checked -> stringResource(R.string.no_reply)
            else -> "—"
        }
        Text(value, fontSize = 14.sp, color = tint, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun ExpandRow(icon: ImageVector, label: String, subtitle: String?, expanded: Boolean, action: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().clickable(onClick = action).heightIn(min = 56.dp)
        .padding(horizontal = 17.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = c.onSurfaceVariant, modifier = Modifier.size(21.dp))
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(label, fontWeight = FontWeight.Medium, fontSize = 15.sp)
            if (subtitle != null) Text(subtitle, color = c.onSurfaceVariant, fontSize = 13.sp)
        }
        Icon(if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
            stringResource(if (expanded) R.string.btn_collapse else R.string.btn_expand), tint = c.onSurfaceVariant)
    }
}

@Composable
private fun CopyButton(label: Int, modifier: Modifier, enabled: Boolean, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, modifier = modifier, enabled = enabled, contentPadding = PaddingValues(8.dp)) {
        Icon(painterResource(R.drawable.ic_copy), null, Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(stringResource(label), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun Journal(logs: List<LogEntry>) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val locale = LocalConfiguration.current.locales[0]
    val time = remember(locale) { SimpleDateFormat("HH:mm:ss", locale) }
    val formatted = remember(logs) {
        logs.asReversed().joinToString("\n") { "${time.format(Date(it.timeMs))}  ${it.message}" }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Text(formatted.ifBlank { stringResource(R.string.logs_empty) },
            modifier = Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState()),
            fontFamily = FontFamily.Monospace, fontSize = 12.sp, lineHeight = 18.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (logs.isNotEmpty()) TextButton(onClick = {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, resources.getString(R.string.share_subject))
                putExtra(Intent.EXTRA_TEXT, formatted)
            }
            runCatching { context.startActivity(Intent.createChooser(intent, resources.getString(R.string.share_chooser))) }
        }) { Text(stringResource(R.string.btn_share)) }
    }
}
