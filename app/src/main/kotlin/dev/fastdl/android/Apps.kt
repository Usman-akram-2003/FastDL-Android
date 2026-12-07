package dev.fastdl.android

import android.content.Context
import android.content.Intent
import android.net.Uri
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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** A video site: its mobile website, opened in FastDL's browser. */
internal data class SiteApp(val name: String, val web: String, val packages: List<String>, val color: Long)

internal val SITE_APPS = listOf(
    SiteApp("Instagram", "https://www.instagram.com/reels/", listOf("com.instagram.android", "com.instagram.lite"), 0xFFD62976),
    SiteApp("Facebook", "https://m.facebook.com/watch/", listOf("com.facebook.katana", "com.facebook.lite"), 0xFF1877F2),
    SiteApp("YouTube", "https://m.youtube.com/", listOf("com.google.android.youtube"), 0xFFFF0000),
    SiteApp("TikTok", "https://www.tiktok.com/", listOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill"), 0xFF161823),
)

/** Opens the site inside FastDL: a Download button follows the video on screen as you swipe. */
internal fun openInFastDL(context: Context, app: SiteApp) =
    context.startActivity(Intent(context, BrowserActivity::class.java).setData(Uri.parse(app.web)))

/** The Apps sheet: opens Instagram, Facebook, YouTube or TikTok inside FastDL, with a Download button on every video. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AppsSheet(onDismiss: () -> Unit) {
    val context = LocalContext.current
    var asking by remember { androidx.compose.runtime.mutableStateOf<SiteApp?>(null) }

    /** App: the real app with FastDL's Download button on its videos (the accessibility switch must be on). */
    fun openApp(app: SiteApp, pkg: String) {
        if (!VideoButtonService.enabled(context) || VideoButtonService.stuck(context)) {
            asking = app
            VideoButtonService.waiting = pkg // opens by itself the moment the switch is turned on
            VideoButtonService.waitingAt = android.os.SystemClock.uptimeMillis()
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
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Pulse.Surface2).padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AppIcon(app)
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
                    // the real app, when installed, with FastDL's Download button on its videos
                    val pkg = remember(app) { app.packages.firstOrNull { context.packageManager.getLaunchIntentForPackage(it) != null } }
                    if (pkg != null) {
                        Spacer(Modifier.width(6.dp))
                        androidx.compose.material3.OutlinedButton(
                            onClick = { openApp(app, pkg) }, shape = RoundedCornerShape(12.dp), contentPadding = compact,
                        ) { Text("App", color = Pulse.Text, fontSize = 14.sp) }
                    }
                }
            }
        }
    }

    asking?.let { app ->
        val stuck = VideoButtonService.stuck(context)
        // Android 13+ blocks accessibility for apps installed from an APK until "Allow restricted settings" (App info → ⋮)
        val restricted = android.os.Build.VERSION.SDK_INT >= 33
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { asking = null },
            title = { Text(if (stuck) "Restart the download button" else "Turn on the download button") },
            text = {
                Text(
                    if (stuck) {
                        "Android paused FastDL's download button (this can happen after FastDL updates). On the next screen, " +
                            "turn \"FastDL download button\" off, then on again. ${app.name} then opens by itself."
                    } else "To put a Download button on videos in ${app.name}, Android needs one switch for FastDL. " +
                        "FastDL uses it only after you open an app with this App button, until you leave it: then it checks which " +
                        "app is in front and finds the video's Share button in that app. It sends nothing anywhere.\n\n" +
                        "On the next screen, turn on \"FastDL download button\" and allow it. If you see a list first, it is " +
                        "under Downloaded apps, Installed apps or Installed services (the name differs between phones). " +
                        "${app.name} then opens by itself, with the button." +
                        if (restricted) "\n\nIf the switch is greyed out: App info → ⋮ (top right) → Allow restricted settings, then tap App again." else "",
                )
            },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    asking = null
                    VideoButtonService.openSwitch(context)
                }) { Text("Turn it on", color = Pulse.Accent, fontWeight = FontWeight.SemiBold) }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = {
                    asking = null
                    if (restricted) runCatching {
                        context.startActivity(
                            Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                }) { Text(if (restricted) "App info" else "Cancel", color = Pulse.Muted) }
            },
        )
    }
}

@Composable
private fun AppIcon(app: SiteApp) {
    // the real app's icon when it is installed (the manifest's <queries> lets FastDL see only these apps), else its letter
    val context = LocalContext.current
    val icon = remember(app) {
        app.packages.firstNotNullOfOrNull { pkg ->
            runCatching { context.packageManager.getApplicationIcon(pkg).toBitmap(96, 96).asImageBitmap() }.getOrNull()
        }
    }
    if (icon != null) {
        androidx.compose.foundation.Image(icon, contentDescription = null, modifier = Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)))
    } else {
        Box(Modifier.size(40.dp).clip(RoundedCornerShape(10.dp)).background(Color(app.color)), contentAlignment = Alignment.Center) {
            Text(app.name.take(1), color = Color.White, fontWeight = FontWeight.Bold, fontSize = 18.sp)
        }
    }
}
