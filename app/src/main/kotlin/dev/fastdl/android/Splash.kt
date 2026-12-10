package dev.fastdl.android

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Keeps track of whether this app launch has already shown the splash (so rotation doesn't replay it). */
internal object SplashState {
    var shown = false
}

/**
 * Kinetic Velocity launch splash: matches FastDL for Windows with radial depth, subtle speed streaks,
 * a rotating cyan-to-amber orbital ring around the logo with glass sheen, 4-lane segmented velocity bar,
 * and a frosted "Powered by Avicenna Stack" badge. Works on Android 10–15+; tap anywhere to skip.
 */
@Composable
internal fun SplashOverlay(onDone: () -> Unit) {
    val light = Pulse.light
    val bgCenter = if (light) Color(0xFFFFFFFF) else Color(0xFF102040)
    val bgMid = if (light) Color(0xFFEEF3FB) else Color(0xFF0A1122)
    val bgEdge = if (light) Color(0xFFDFE9F7) else Color(0xFF0B0F14) // matches @color/fastdl_bg for zero-flicker handoff
    val cyan = if (light) Color(0xFF0099E6) else Color(0xFF00D4FF)
    val blue = if (light) Color(0xFF1F5FD6) else Color(0xFF2D7DFF)
    val amber = if (light) Color(0xFFF58200) else Color(0xFFFF9D00)
    val titleColor = if (light) Color(0xFF0B1326) else Color(0xFFF4F8FF)
    val subColor = if (light) Color(0xFF53647F) else Color(0xFF88A0C7)
    val gridColor = if (light) Color(0x0E1F5FD6) else Color(0x0D5AC8FA)
    val trackColor = if (light) Color(0x1F1F5FD6) else Color(0x225AC8FA)
    val pillBg = if (light) Color(0xCCFFFFFF) else Color(0xB80F182E)
    val pillBorder = if (light) Color(0x291F5FD6) else Color(0x2E5AC8FA)
    val pillFg = if (light) Color(0xFF0F1B33) else Color(0xFFEDF4FF)
    val pillMuted = if (light) Color(0xFF5A6C87) else Color(0xFF869CC0)

    val easeOut = remember { CubicBezierEasing(0.16f, 1f, 0.3f, 1f) }
    val tileScale = remember { Animatable(0.82f) }
    val tileAlpha = remember { Animatable(0f) }
    val textProgress = remember { Animatable(0f) }
    val brandProgress = remember { Animatable(0f) }
    val streakProgress = remember { Animatable(0f) }
    val sheenProgress = remember { Animatable(-0.6f) }
    val laneProgress = remember { Animatable(0f) }
    val exitProgress = remember { Animatable(0f) }
    var skipping by remember { mutableStateOf(false) }

    val infinite = rememberInfiniteTransition(label = "splashLoop")
    val ringAngle by infinite.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(2400, easing = LinearEasing)),
        label = "ring",
    )
    val innerAngle by infinite.animateFloat(
        initialValue = 360f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(tween(9000, easing = LinearEasing)),
        label = "innerRing",
    )
    val glowPulse by infinite.animateFloat(
        initialValue = 0.36f,
        targetValue = 0.66f,
        animationSpec = infiniteRepeatable(tween(1500, easing = FastOutSlowInEasing), RepeatMode.Reverse),
        label = "glow",
    )

    LaunchedEffect(Unit) {
        launch { tileScale.animateTo(1f, spring(dampingRatio = 0.68f, stiffness = Spring.StiffnessMediumLow)) }
        launch { tileAlpha.animateTo(1f, tween(360, easing = easeOut)) }
        launch { streakProgress.animateTo(1f, tween(1350, easing = CubicBezierEasing(0.22f, 1f, 0.36f, 1f))) }
        launch {
            delay(120)
            textProgress.animateTo(1f, tween(480, easing = easeOut))
        }
        launch {
            delay(240)
            sheenProgress.animateTo(1.6f, tween(850, easing = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)))
        }
        launch {
            delay(240)
            laneProgress.animateTo(1f, tween(920, easing = CubicBezierEasing(0.22f, 1f, 0.36f, 1f)))
        }
        launch {
            delay(280)
            brandProgress.animateTo(1f, tween(520, easing = easeOut))
        }
        delay(1450)
        if (!skipping) {
            exitProgress.animateTo(1f, tween(380, easing = FastOutSlowInEasing))
            SplashState.shown = true
            onDone()
        }
    }

    LaunchedEffect(skipping) {
        if (skipping) {
            exitProgress.animateTo(1f, tween(220, easing = FastOutSlowInEasing))
            SplashState.shown = true
            onDone()
        }
    }

    val exit = exitProgress.value
    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer {
                alpha = 1f - exit
                val s = 1f + 0.035f * exit
                scaleX = s
                scaleY = s
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { skipping = true },
    ) {
        // Atmospheric backdrop: radial depth, architectural grid, dual aura blooms, and diagonal speed streaks
        Canvas(Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val center = Offset(w * 0.5f, h * 0.42f)

            drawRect(
                brush = Brush.radialGradient(
                    0f to bgCenter,
                    0.56f to bgMid,
                    1f to bgEdge,
                    center = center,
                    radius = maxOf(w, h) * 0.78f,
                ),
            )

            // Faint center-weighted precision grid
            val step = 44.dp.toPx()
            val maxDist = minOf(w, h) * 0.65f
            var x = (w % step) / 2f
            while (x < w) {
                val factor = (1f - kotlin.math.abs(x - center.x) / maxDist).coerceIn(0f, 1f)
                if (factor > 0.05f) {
                    drawLine(
                        color = gridColor.copy(alpha = gridColor.alpha * factor),
                        start = Offset(x, (center.y - maxDist).coerceAtLeast(0f)),
                        end = Offset(x, (center.y + maxDist).coerceAtMost(h)),
                        strokeWidth = 1.dp.toPx(),
                    )
                }
                x += step
            }
            var y = (h % step) / 2f
            while (y < h) {
                val factor = (1f - kotlin.math.abs(y - center.y) / maxDist).coerceIn(0f, 1f)
                if (factor > 0.05f) {
                    drawLine(
                        color = gridColor.copy(alpha = gridColor.alpha * factor),
                        start = Offset((center.x - maxDist).coerceAtLeast(0f), y),
                        end = Offset((center.x + maxDist).coerceAtMost(w), y),
                        strokeWidth = 1.dp.toPx(),
                    )
                }
                y += step
            }

            // Dual ambient aura blooms matching the cyan/amber FastDL bolts
            val auraAlpha = tileAlpha.value * (if (light) 0.14f else 0.22f)
            drawCircle(
                brush = Brush.radialGradient(
                    0f to cyan.copy(alpha = auraAlpha),
                    1f to Color.Transparent,
                    center = Offset(w * 0.28f, h * 0.30f),
                    radius = w * 0.62f,
                ),
                center = Offset(w * 0.28f, h * 0.30f),
                radius = w * 0.62f,
            )
            drawCircle(
                brush = Brush.radialGradient(
                    0f to amber.copy(alpha = auraAlpha),
                    1f to Color.Transparent,
                    center = Offset(w * 0.74f, h * 0.60f),
                    radius = w * 0.58f,
                ),
                center = Offset(w * 0.74f, h * 0.60f),
                radius = w * 0.58f,
            )

            // Diagonal high-speed data streaks sweeping swiftly across the canvas
            val sp = streakProgress.value
            val streakAlpha = (if (sp < 0.25f) sp / 0.25f else (1f - sp) / 0.75f).coerceIn(0f, 1f) *
                (if (light) 0.24f else 0.34f)
            if (streakAlpha > 0.01f) {
                rotate(degrees = -28f, pivot = center) {
                    val lanes = listOf(
                        Triple(0.20f, 0.36f, cyan),
                        Triple(0.36f, 0.26f, amber),
                        Triple(0.52f, 0.44f, cyan),
                        Triple(0.68f, 0.30f, amber),
                        Triple(0.82f, 0.34f, blue),
                    )
                    val travel = w * 1.9f
                    lanes.forEachIndexed { idx, (yFrac, lenFrac, color) ->
                        val localP = ((sp * 1.15f) - idx * 0.06f).coerceIn(0f, 1f)
                        val sx = -w * 0.45f + travel * localP
                        val sy = h * yFrac
                        val len = w * lenFrac
                        drawLine(
                            brush = Brush.horizontalGradient(
                                0f to Color.Transparent,
                                0.5f to color.copy(alpha = streakAlpha),
                                1f to Color.Transparent,
                                startX = sx,
                                endX = sx + len,
                            ),
                            start = Offset(sx, sy),
                            end = Offset(sx + len, sy),
                            strokeWidth = if (idx == 2) 2.4.dp.toPx() else 1.7.dp.toPx(),
                            cap = StrokeCap.Round,
                        )
                    }
                }
            }
        }

        // Center hero lockup: orbital emblem, wordmark, tagline, and 4-lane segmented velocity bar
        Column(
            modifier = Modifier
                .align(Alignment.Center)
                .padding(bottom = 44.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                modifier = Modifier.size(152.dp),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(Modifier.fillMaxSize()) {
                    val r = size.minDimension / 2f
                    // Pulsing dual-color halo behind the icon tile
                    drawCircle(
                        brush = Brush.radialGradient(
                            0f to cyan.copy(alpha = glowPulse * 0.52f),
                            0.55f to blue.copy(alpha = glowPulse * 0.22f),
                            1f to Color.Transparent,
                            center = center,
                            radius = r,
                        ),
                        radius = r,
                    )
                    // Outer kinetic dual-gradient orbital ring
                    val outerStroke = 2.6.dp.toPx()
                    rotate(degrees = ringAngle, pivot = center) {
                        drawCircle(
                            brush = Brush.sweepGradient(
                                0.00f to Color.Transparent,
                                0.20f to cyan,
                                0.38f to blue,
                                0.52f to Color.Transparent,
                                0.78f to amber,
                                0.96f to Color.Transparent,
                                1.00f to Color.Transparent,
                                center = center,
                            ),
                            radius = r - outerStroke,
                            style = Stroke(width = outerStroke, cap = StrokeCap.Round),
                        )
                    }
                    // Counter-rotating dashed precision inner ring
                    rotate(degrees = innerAngle, pivot = center) {
                        drawCircle(
                            color = cyan.copy(alpha = 0.28f),
                            radius = r - 10.dp.toPx(),
                            style = Stroke(
                                width = 1.dp.toPx(),
                                pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 12f)),
                            ),
                        )
                    }
                }

                // FastDL rounded-square logo tile with entrance spring + diagonal glass sheen
                Box(
                    modifier = Modifier
                        .size(98.dp)
                        .graphicsLayer {
                            scaleX = tileScale.value
                            scaleY = tileScale.value
                            alpha = tileAlpha.value
                        }
                        .shadow(22.dp, RoundedCornerShape(24.dp), ambientColor = cyan, spotColor = blue)
                        .clip(RoundedCornerShape(24.dp))
                        .background(Color(0xFF0B122F))
                        .border(1.dp, Color.White.copy(alpha = 0.16f), RoundedCornerShape(24.dp)),
                ) {
                    Image(
                        painter = painterResource(R.drawable.logo),
                        contentDescription = "FastDL",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                    // Animated glass sheen sweep across the tile
                    val sp = sheenProgress.value
                    if (sp in -0.5f..1.5f) {
                        Canvas(Modifier.fillMaxSize()) {
                            val bandX = size.width * sp
                            val bandW = size.width * 0.55f
                            rotate(degrees = -22f, pivot = center) {
                                drawRect(
                                    brush = Brush.horizontalGradient(
                                        0f to Color.Transparent,
                                        0.5f to Color.White.copy(alpha = 0.38f),
                                        1f to Color.Transparent,
                                        startX = bandX - bandW / 2f,
                                        endX = bandX + bandW / 2f,
                                    ),
                                    topLeft = Offset(bandX - bandW / 2f, -size.height * 0.4f),
                                    size = Size(bandW, size.height * 1.8f),
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(22.dp))

            // Two-tone FastDL wordmark
            val tp = textProgress.value
            val titleBrush = Brush.linearGradient(listOf(cyan, blue, amber))
            Text(
                text = buildAnnotatedString {
                    withStyle(SpanStyle(color = titleColor)) { append("Fast") }
                    withStyle(SpanStyle(brush = titleBrush)) { append("DL") }
                },
                fontSize = 38.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = (-1.1).sp,
                modifier = Modifier.graphicsLayer {
                    alpha = tp
                    translationY = (1f - tp) * 14.dp.toPx()
                },
            )

            Spacer(Modifier.height(6.dp))

            Text(
                text = "MULTI-CONNECTION DOWNLOAD ENGINE",
                fontSize = 10.5.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 2.4.sp,
                color = subColor,
                modifier = Modifier.graphicsLayer {
                    alpha = tp
                    translationY = (1f - tp) * 10.dp.toPx()
                },
            )

            Spacer(Modifier.height(24.dp))

            // 4-lane segmented velocity bar mirroring FastDL's parallel segmented transfers
            Canvas(
                modifier = Modifier
                    .width(196.dp)
                    .height(4.5.dp)
                    .alpha(tp),
            ) {
                val lanes = 4
                val gap = 6.dp.toPx()
                val segW = (size.width - gap * (lanes - 1)) / lanes
                val rad = CornerRadius(size.height / 2f, size.height / 2f)
                val lp = laneProgress.value
                for (i in 0 until lanes) {
                    val left = i * (segW + gap)
                    drawRoundRect(
                        color = trackColor,
                        topLeft = Offset(left, 0f),
                        size = Size(segW, size.height),
                        cornerRadius = rad,
                    )
                    val segP = ((lp - i * 0.14f) / 0.58f).coerceIn(0f, 1f)
                    if (segP > 0f) {
                        val fillBrush = if (i == lanes - 1) {
                            Brush.horizontalGradient(listOf(cyan, amber), startX = left, endX = left + segW)
                        } else {
                            Brush.horizontalGradient(listOf(blue, cyan), startX = left, endX = left + segW)
                        }
                        drawRoundRect(
                            brush = fillBrush,
                            topLeft = Offset(left, 0f),
                            size = Size(segW * segP, size.height),
                            cornerRadius = rad,
                        )
                    }
                }
            }
        }

        // Frosted studio badge at the bottom: "Powered by Avicenna Stack"
        val bp = brandProgress.value
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 28.dp)
                .graphicsLayer {
                    alpha = bp
                    translationY = (1f - bp) * 12.dp.toPx()
                }
                .clip(RoundedCornerShape(999.dp))
                .background(pillBg)
                .border(1.dp, pillBorder, RoundedCornerShape(999.dp))
                .padding(start = 10.dp, end = 18.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(11.dp),
        ) {
            Image(
                painter = painterResource(R.drawable.avicenna),
                contentDescription = "Avicenna Stack",
                modifier = Modifier.size(34.dp),
            )
            Column {
                Text(
                    text = "POWERED BY",
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.6.sp,
                    color = pillMuted,
                    lineHeight = 11.sp,
                )
                Text(
                    text = "Avicenna Stack",
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = pillFg,
                    lineHeight = 16.sp,
                )
            }
        }
    }
}
