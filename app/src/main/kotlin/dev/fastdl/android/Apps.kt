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

/** A video site: its mobile website (opened in FastDL) and its app, if installed (opened with the Download button). */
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

/** Which app the "App" button is explaining the accessibility switch for right now. */
private typealias Asking = Pair<SiteApp, String>

/**
 * The Apps sheet: Instagram, Facebook, YouTube and TikTok. "In FastDL" opens the site inside FastDL (a Download button
 * on every video); "App" opens the real app with a Download button above the Share button of each video. The first
 * time, "App" explains and opens Android's accessibility settings, where the user switches FastDL's button on.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppsSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var asking by remember { mutableStateOf<Asking?>(null) }

    fun openApp(app: SiteApp, pkg: String) {
        if (!VideoButtonService.enabled(context) || VideoButtonService.stuck(context)) {
            asking = app to pkg
        } else {
            VideoButtonService.openWithButton(context, pkg)
            onDismiss()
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
                        "App: the real app opens with a Download button above each video's Share button.",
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

    asking?.let { (app, _) ->
        val stuck = VideoButtonService.stuck(context)
        // Android 13+ blocks accessibility for apps installed from an APK until "Allow restricted settings" (App info → ⋮)
        val restricted = android.os.Build.VERSION.SDK_INT >= 33
        AlertDialog(
            onDismissRequest = { asking = null },
            title = { Text(if (stuck) "Restart the download button" else "Turn on the download button") },
            text = {
                Text(
                    if (stuck) {
                        "Android paused FastDL's download button (this can happen after FastDL updates). On the next screen: " +
                            "Installed apps → FastDL download button → Off, then On again. Then come back and tap App again."
                    } else "To put a Download button on videos in ${app.name}, Android needs FastDL's accessibility switch. " +
                        "It works only in Instagram, Facebook, YouTube and TikTok, reads only which buttons are on screen there, " +
                        "and sends nothing anywhere.\n\nOn the next screen: Installed apps → FastDL download button → On. " +
                        "Then come back and tap App again." +
                        if (restricted) "\n\nIf the switch is greyed out: App info → FastDL → ⋮ (top right) → Allow restricted settings, then try again." else "",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    asking = null
                    runCatching { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                }) { Text("Open settings", color = Pulse.Accent, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = {
                if (restricted) {
                    TextButton(onClick = {
                        asking = null
                        runCatching {
                            context.startActivity(
                                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        }
                    }) { Text("App info", color = Pulse.Muted) }
                } else {
                    TextButton(onClick = { asking = null }) { Text("Cancel", color = Pulse.Muted) }
                }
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
