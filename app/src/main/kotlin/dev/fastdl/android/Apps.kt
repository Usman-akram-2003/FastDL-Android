package dev.fastdl.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap

/** A video site: its mobile website (opened in FastDL) and its app, if installed (opened with the bubble). */
internal data class SiteApp(val name: String, val web: String, val packages: List<String>, val color: Long)

internal val SITE_APPS = listOf(
    SiteApp("Instagram", "https://www.instagram.com/reels/", listOf("com.instagram.android", "com.instagram.lite"), 0xFFD62976),
    SiteApp("Facebook", "https://m.facebook.com/watch/", listOf("com.facebook.katana", "com.facebook.lite"), 0xFF1877F2),
    SiteApp("YouTube", "https://m.youtube.com/", listOf("com.google.android.youtube"), 0xFFFF0000),
    SiteApp("TikTok", "https://www.tiktok.com/", listOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill"), 0xFF161823),
)

private fun installedPackage(context: Context, app: SiteApp) =
    app.packages.firstOrNull { context.packageManager.getLaunchIntentForPackage(it) != null }

/** Opens the site inside FastDL: a Download button follows the video on screen as you swipe. */
internal fun openInFastDL(context: Context, app: SiteApp) =
    context.startActivity(Intent(context, BrowserActivity::class.java).setData(Uri.parse(app.web)))

/** Opens the real app with the FastDL bubble over it (the bubble shows only for apps opened this way). */
private fun openWithBubble(context: Context, app: SiteApp, pkg: String) {
    BubbleService.start(context, pkg, app.name)
    context.packageManager.getLaunchIntentForPackage(pkg)?.let { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

/** Which permission the "Open the app" button is explaining right now. */
private enum class Ask { OVERLAY, USAGE }

/**
 * The Apps sheet: Instagram, Facebook, YouTube and TikTok. "In FastDL" opens the site inside FastDL (a Download button
 * on every video); "App" opens the real app with the FastDL bubble. The first time, "App" explains and asks for the two
 * permissions the bubble needs: Display over other apps (required) and Usage access (so it hides when the app is left).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppsSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var asking by remember { mutableStateOf<Pair<Ask, Pair<SiteApp, String>>?>(null) }

    fun openApp(app: SiteApp, pkg: String) {
        val prefs = context.getSharedPreferences("ui", Context.MODE_PRIVATE)
        when {
            !BubbleService.canShow(context) -> asking = Ask.OVERLAY to (app to pkg)
            !BubbleService.hasUsageAccess(context) && !prefs.getBoolean("usageAsked", false) -> asking = Ask.USAGE to (app to pkg)
            else -> {
                openWithBubble(context, app, pkg)
                onDismiss()
            }
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Pulse.Surface, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column {
                Text("Download from apps", fontSize = 21.sp, fontWeight = FontWeight.SemiBold, color = Pulse.Text)
                Text(
                    "In FastDL: the site opens here, with a Download button on every video as you swipe (sign in once for reels that need it). " +
                        "App: the real app opens with the FastDL bubble. Copy a video's link, then tap the bubble.",
                    fontSize = 13.sp, color = Pulse.Muted,
                )
            }
            for (app in SITE_APPS) {
                val pkg = remember(app) { installedPackage(context, app) }
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Pulse.Surface2).padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AppIcon(app, pkg)
                    Spacer(Modifier.width(12.dp))
                    // the name on one line: compact buttons leave it the room ("Instag-ram" wrapped before)
                    Text(
                        app.name, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Pulse.Text, maxLines = 1, softWrap = false,
                        modifier = Modifier.weight(1f),
                    )
                    val compact = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                    Button(
                        onClick = { openInFastDL(context, app); onDismiss() }, shape = RoundedCornerShape(12.dp), contentPadding = compact,
                        colors = ButtonDefaults.buttonColors(containerColor = Pulse.Accent, contentColor = Pulse.OnAccent),
                    ) { Text("In FastDL", fontWeight = FontWeight.SemiBold, fontSize = 14.sp) }
                    if (pkg != null) {
                        Spacer(Modifier.width(6.dp))
                        OutlinedButton(onClick = { openApp(app, pkg) }, shape = RoundedCornerShape(12.dp), contentPadding = compact) {
                            Text("App", color = Pulse.Text, fontSize = 14.sp)
                        }
                    }
                }
            }
        }
    }

    asking?.let { (what, target) ->
        val (app, pkg) = target
        AlertDialog(
            onDismissRequest = { asking = null },
            title = { Text(if (what == Ask.OVERLAY) "Allow the FastDL bubble" else "Hide the bubble when you leave ${app.name}?") },
            text = {
                Text(
                    if (what == Ask.OVERLAY) {
                        "To float over ${app.name}, Android needs \"Display over other apps\" for FastDL. " +
                            "Turn it on for FastDL on the next screen, then come back and tap App again."
                    } else {
                        "With \"Usage access\", FastDL sees when you leave ${app.name} and removes the bubble at once, so it never " +
                            "shows when you open ${app.name} yourself. Without it, hold the bubble to remove it (it also goes after 15 minutes)."
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    asking = null
                    val intent = if (what == Ask.OVERLAY) {
                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                    } else {
                        context.getSharedPreferences("ui", Context.MODE_PRIVATE).edit().putBoolean("usageAsked", true).apply()
                        Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
                    }
                    runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                }) { Text(if (what == Ask.OVERLAY) "Open settings" else "Allow", color = Pulse.Accent, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = {
                TextButton(onClick = {
                    asking = null
                    if (what == Ask.USAGE) { // without it: the bubble works, and goes after 15 minutes or a long press
                        context.getSharedPreferences("ui", Context.MODE_PRIVATE).edit().putBoolean("usageAsked", true).apply()
                        openWithBubble(context, app, pkg)
                        onDismiss()
                    }
                }) { Text(if (what == Ask.OVERLAY) "Cancel" else "Not now", color = Pulse.Muted) }
            },
        )
    }
}

@Composable
private fun AppIcon(app: SiteApp, pkg: String?) {
    val context = LocalContext.current
    val icon = remember(pkg) {
        pkg?.let { runCatching { context.packageManager.getApplicationIcon(it).toBitmap(96, 96).asImageBitmap() }.getOrNull() }
    }
    if (icon != null) {
        Image(icon, contentDescription = null, modifier = Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)))
    } else {
        Box(Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)).background(Color(app.color)), contentAlignment = Alignment.Center) {
            Text(app.name.take(1), color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp)
        }
    }
}
