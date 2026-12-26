package com.androksi.ui

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import com.androksi.BuildConfig
import com.androksi.ProjectLinks
import com.androksi.R

internal enum class ProjectPage { MAIN, ABOUT, PRIVACY, SUPPORT }

internal fun openProjectUrl(context: Context, url: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()).addCategory(Intent.CATEGORY_BROWSABLE))
    } catch (_: Exception) {
        Toast.makeText(context, R.string.external_error, Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun Panel(body: @Composable ColumnScope.() -> Unit) {
    Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surface) { Column(content = body) }
}

@Composable
private fun DividerInset() {
    HorizontalDivider(Modifier.padding(start = 70.dp), color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
internal fun ProjectAction(
    title: String, description: String, icon: ImageVector? = null,
    @DrawableRes image: Int? = null, accent: Color = MaterialTheme.colorScheme.primary,
    enabled: Boolean = true, external: Boolean = false, onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        .padding(horizontal = 16.dp, vertical = 15.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(40.dp).clip(CircleShape).background(accent.copy(alpha = .14f)),
            contentAlignment = Alignment.Center) {
            if (image != null) Icon(painterResource(image), null, Modifier.size(22.dp), tint = accent)
            else if (icon != null) Icon(icon, null, Modifier.size(21.dp), tint = accent)
        }
        Column(Modifier.weight(1f).padding(horizontal = 13.dp)) {
            Text(title, fontSize = 16.sp, lineHeight = 21.sp, fontWeight = FontWeight.Medium)
            if (description.isNotBlank()) {
                Spacer(Modifier.height(3.dp))
                Text(description, color = colors.onSurfaceVariant, fontSize = 13.sp, lineHeight = 18.sp)
            }
        }
        if (external) Icon(painterResource(R.drawable.ic_external), null, Modifier.size(17.dp),
            tint = colors.onSurfaceVariant)
        else if (enabled) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = colors.onSurfaceVariant)
        else CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
    }
}

@Composable
internal fun ProjectMenu(navigate: (ProjectPage) -> Unit) {
    Panel {
        ProjectAction(stringResource(R.string.card_about), stringResource(R.string.about_menu, BuildConfig.VERSION_NAME),
            Icons.Default.Info) { navigate(ProjectPage.ABOUT) }
        DividerInset()
        ProjectAction(stringResource(R.string.support_title), stringResource(R.string.support_menu),
            Icons.Default.Favorite, accent = pink()) { navigate(ProjectPage.SUPPORT) }
    }
}

@Composable private fun pink() = if (MaterialTheme.colorScheme.background.red < .5f) Color(0xFFFF9DC4) else Color(0xFFAB2464)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ProjectScreen(page: ProjectPage, back: () -> Unit, navigate: (ProjectPage) -> Unit) {
    val heading = when (page) {
        ProjectPage.PRIVACY -> R.string.privacy_short
        ProjectPage.SUPPORT -> R.string.support_title
        else -> R.string.card_about
    }
    Column(Modifier.fillMaxSize().navigationBarsPadding(), horizontalAlignment = Alignment.CenterHorizontally) {
        TopAppBar(
            title = { Text(stringResource(heading), fontSize = 21.sp, fontWeight = FontWeight.Bold) },
            navigationIcon = { IconButton(onClick = back) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.desc_back))
            } },
            colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
        )
        key(page) {
            Column(Modifier.widthIn(max = 600.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = 16.dp, top = 6.dp, end = 16.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                when (page) {
                    ProjectPage.ABOUT -> AboutPanel { navigate(ProjectPage.PRIVACY) }
                    ProjectPage.SUPPORT -> SupportPanel()
                    ProjectPage.PRIVACY -> PrivacyPanel()
                    else -> Unit
                }
            }
        }
    }
}

@Composable
private fun Heading(label: Int) {
    Text(stringResource(label), Modifier.padding(start = 5.dp, top = 5.dp), color = MaterialTheme.colorScheme.primary,
        fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
}

@Composable
private fun AboutPanel(policy: () -> Unit) {
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth().background(
        Brush.linearGradient(listOf(Color(0xFF102E5A), Color(0xFF005F70))), RoundedCornerShape(23.dp)
    ).padding(20.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Image(painterResource(R.drawable.ic_mark), null, Modifier.size(48.dp))
            Spacer(Modifier.width(14.dp))
            Column {
                Text(stringResource(R.string.app_name), fontSize = 24.sp, color = Color.White, fontWeight = FontWeight.Bold)
                Text(stringResource(R.string.project_version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE),
                    fontSize = 13.sp, color = Color(0xFFB5E4F6))
            }
        }
        Spacer(Modifier.height(15.dp))
        Text(stringResource(R.string.about_text), color = Color(0xFFE3F2FD), fontSize = 14.sp, lineHeight = 20.sp)
    }
    Panel {
        UpdateAction()
        DividerInset()
        ProjectAction(stringResource(R.string.website), "github.com/${ProjectLinks.REPO}",
            image = R.drawable.ic_globe, external = true) { openProjectUrl(context, ProjectLinks.HOME) }
        DividerInset()
        ProjectAction(stringResource(R.string.privacy_title), stringResource(R.string.privacy_caption),
            image = R.drawable.ic_guard, onClick = policy)
    }
    Heading(R.string.social_title)
    Panel {
        ProjectAction("YouTube", "@VovanichYTV", image = R.drawable.ic_youtube, accent = pink(),
            external = true) { openProjectUrl(context, ProjectLinks.YOUTUBE) }
        DividerInset()
        ProjectAction("Telegram", "@VovanichYTV", image = R.drawable.ic_plane, external = true) {
            openProjectUrl(context, ProjectLinks.TELEGRAM)
        }
        DividerInset()
        ProjectAction("Twitch", "vovanichytv", image = R.drawable.ic_twitch,
            accent = if (MaterialTheme.colorScheme.background.red < .5f) Color(0xFFCAB2FF) else Color(0xFF6D32C2),
            external = true) { openProjectUrl(context, ProjectLinks.TWITCH) }
    }
}

@Composable
private fun Callout(title: Int, subtitle: Int, support: Boolean) {
    val gradient = if (support) listOf(Color(0xFF762551), Color(0xFFA53465))
        else listOf(Color(0xFF14305D), Color(0xFF075F71))
    Column(Modifier.fillMaxWidth().background(Brush.linearGradient(gradient), RoundedCornerShape(23.dp))
        .padding(22.dp)) {
        if (support) Icon(Icons.Default.Favorite, null, Modifier.size(38.dp), tint = Color(0xFFFFD6E4))
        else Icon(painterResource(R.drawable.ic_guard), null, Modifier.size(34.dp), tint = Color(0xFF95F6EB))
        Spacer(Modifier.height(14.dp))
        Text(stringResource(title), fontWeight = FontWeight.Bold, color = Color.White, fontSize = 21.sp, lineHeight = 26.sp)
        Spacer(Modifier.height(7.dp))
        Text(stringResource(subtitle), fontSize = 15.sp, lineHeight = 22.sp, color = Color.White.copy(alpha = .93f))
    }
}

@Composable
private fun SupportPanel() {
    val context = LocalContext.current
    Callout(R.string.thanks, R.string.support_intro, true)
    Heading(R.string.choose_support)
    Panel {
        ProjectAction("DonationAlerts", stringResource(R.string.donation_hint), Icons.Default.Favorite,
            accent = pink(), external = true) { openProjectUrl(context, ProjectLinks.DONATION_ALERTS) }
    }
    Panel {
        ProjectAction(stringResource(R.string.cloud_tips), stringResource(R.string.donation_hint),
            Icons.Default.Favorite, external = true) { openProjectUrl(context, ProjectLinks.CLOUD_TIPS) }
    }
    Text(stringResource(R.string.support_privacy), Modifier.padding(horizontal = 6.dp),
        fontSize = 13.sp, lineHeight = 19.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun PrivacyPanel() {
    val context = LocalContext.current
    Text(stringResource(R.string.privacy_title), Modifier.padding(horizontal = 4.dp),
        fontWeight = FontWeight.Bold, fontSize = 23.sp, lineHeight = 28.sp)
    Callout(R.string.privacy_head, R.string.privacy_note, false)
    listOf(
        R.string.privacy_local to R.string.privacy_local_text,
        R.string.privacy_network to R.string.privacy_network_text,
        R.string.privacy_backup to R.string.privacy_backup_text,
        R.string.privacy_services to R.string.privacy_services_text,
        R.string.privacy_control to R.string.privacy_control_text,
        R.string.privacy_terms to R.string.privacy_terms_text,
    ).forEach { (title, body) ->
        Panel {
            Column(Modifier.padding(18.dp)) {
                Text(stringResource(title), fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                Text(stringResource(body), color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 14.sp, lineHeight = 21.sp)
            }
        }
    }
    OutlinedButton(onClick = { openProjectUrl(context, ProjectLinks.POLICY) }, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.privacy_online))
    }
}
