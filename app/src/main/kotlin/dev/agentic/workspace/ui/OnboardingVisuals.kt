package dev.agentic.workspace.ui

import android.graphics.Typeface
import android.os.Build
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.io.File
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

data class GoogleSansFamilies(
    val regular: FontFamily,
    val medium: FontFamily,
    val bold: FontFamily
)

/**
 * Resolves the device's genuine Google Sans / Google Sans Flex font files across weights
 * when available on Pixel/Android devices, falling back cleanly to sans-serif.
 */
@Composable
fun rememberGoogleSansFamilies(): GoogleSansFamilies {
    return remember {
        fun loadWeight(weight: Int, androidStyle: Int): FontFamily {
            val tf = runCatching {
                val flexCandidates = listOf(
                    File("/product/fonts/GoogleSansFlex-Regular.ttf"),
                    File("/system/fonts/GoogleSansFlex-Regular.ttf")
                )
                val flex = flexCandidates.firstOrNull { it.exists() && it.canRead() }
                if (flex != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    Typeface.Builder(flex)
                        .setFontVariationSettings("'wght' $weight")
                        .build()
                } else {
                    val staticCandidates = when {
                        weight >= 650 -> listOf(
                            "/product/fonts/GoogleSans-Bold.ttf",
                            "/product/fonts/GoogleSansDisplay-Bold.ttf",
                            "/product/fonts/GoogleSans-Regular.ttf",
                            "/system/fonts/GoogleSans-Regular.ttf"
                        )
                        weight >= 500 -> listOf(
                            "/product/fonts/GoogleSans-Medium.ttf",
                            "/product/fonts/GoogleSansDisplay-Medium.ttf",
                            "/product/fonts/GoogleSans-Regular.ttf",
                            "/system/fonts/GoogleSans-Regular.ttf"
                        )
                        else -> listOf(
                            "/product/fonts/GoogleSans-Regular.ttf",
                            "/product/fonts/GoogleSansDisplay-Regular.ttf",
                            "/system/fonts/GoogleSans-Regular.ttf"
                        )
                    }
                    val staticFile = staticCandidates.map(::File).firstOrNull { it.exists() && it.canRead() }
                    if (staticFile != null) {
                        val base = Typeface.createFromFile(staticFile)
                        if (androidStyle != Typeface.NORMAL && staticFile.name.contains("Regular", ignoreCase = true)) {
                            Typeface.create(base, androidStyle)
                        } else {
                            base
                        }
                    } else {
                        Typeface.create("google-sans", androidStyle)
                    }
                }
            }.getOrNull()
            return if (tf != null) FontFamily(tf) else FontFamily.SansSerif
        }

        GoogleSansFamilies(
            regular = loadWeight(400, Typeface.NORMAL),
            medium = loadWeight(550, Typeface.NORMAL),
            bold = loadWeight(700, Typeface.BOLD)
        )
    }
}

val ANTIGRAVITY_LOADING_TIPS: List<String> = listOf(
    "Tip: Hold the Settings button in the sidebar for 10 seconds to access extra Host Settings.",
    "Tip: Rotate your phone to landscape anytime to switch into multi-column Tablet workspace mode.",
    "Tip: Tap the snow ridge right above the chat bar whenever you want to hide the snow effect.",
    "Tip: Swipe on the right backdrop gap of an open sidebar to dismiss it smoothly.",
    "Tip: Large chats load newest messages first — scroll up to stream older history progressively.",
    "Tip: Launch any local dev server and view it side-by-side using Split Web Preview in Host Settings."
)

@Composable
fun CyclingLoadingTip(
    fontFamily: FontFamily,
    modifier: Modifier = Modifier,
    tips: List<String> = ANTIGRAVITY_LOADING_TIPS,
    intervalMs: Long = 4500L
) {
    var tipIndex by remember { mutableIntStateOf(0) }
    LaunchedEffect(tips.size) {
        if (tips.size <= 1) return@LaunchedEffect
        while (true) {
            delay(intervalMs)
            tipIndex = (tipIndex + 1) % tips.size
        }
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp),
        contentAlignment = Alignment.Center
    ) {
        AnimatedContent(
            targetState = tipIndex,
            transitionSpec = {
                (fadeIn(tween(420)) + slideInVertically(tween(420)) { it / 4 })
                    .togetherWith(fadeOut(tween(260)) + slideOutVertically(tween(260)) { -it / 4 })
            },
            label = "loadingTipCrossfade"
        ) { idx ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    imageVector = Icons.Default.AutoAwesome,
                    contentDescription = null,
                    tint = Color(0xFF8AB4F8).copy(alpha = 0.85f),
                    modifier = Modifier.size(14.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = tips[idx],
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = fontFamily,
                        fontSize = 12.sp,
                        lineHeight = 17.sp
                    ),
                    color = Color(0xFFBDC1C6).copy(alpha = 0.88f),
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

/**
 * Clean-room, 100% original Jetpack Compose Canvas aurora luminescence effect.
 * Layers multiple fluid radial gradients and organic wave paths concentrated at the bottom edge
 * with continuous infinite harmonic motion and native horizontal diffusion blur on Android 12+.
 */
@Composable
fun CleanRoomAuroraGlow(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "cleanRoomAurora")

    val phaseA by transition.animateFloat(
        initialValue = 0f,
        targetValue = (2f * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 11000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "auroraPhaseA"
    )
    val phaseB by transition.animateFloat(
        initialValue = 0f,
        targetValue = (2f * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 15500, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "auroraPhaseB"
    )
    val breatheScale by transition.animateFloat(
        initialValue = 0.88f,
        targetValue = 1.16f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 6400, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "auroraBreathe"
    )
    val alphaShift by transition.animateFloat(
        initialValue = 0.72f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 5200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "auroraAlpha"
    )

    val blurModifier = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        Modifier.blur(80.dp)
    } else {
        Modifier
    }

    Canvas(
        modifier = modifier
            .fillMaxSize()
            .then(blurModifier)
    ) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas

        // 1. Deep Electric Neon Blue Anchor Plume (bottom-left to center drift)
        val blueCx = w * (0.28f + 0.16f * sin(phaseA))
        val blueCy = h * (0.94f + 0.04f * cos(phaseB))
        val blueRadius = maxOf(w, h) * 0.54f * breatheScale
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    Color(0xFF1A73E8).copy(alpha = 0.56f * alphaShift),
                    Color(0xFF00B0FF).copy(alpha = 0.28f * alphaShift),
                    Color.Transparent
                ),
                center = Offset(blueCx, blueCy),
                radius = blueRadius
            ),
            radius = blueRadius,
            center = Offset(blueCx, blueCy)
        )

        // 2. Deep Violet / Indigo Plume (bottom-right to center drift)
        val purpleCx = w * (0.74f - 0.18f * cos(phaseA * 0.85f))
        val purpleCy = h * (0.92f + 0.05f * sin(phaseB))
        val purpleRadius = maxOf(w, h) * 0.50f * (2.04f - breatheScale)
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    Color(0xFF7C4DFF).copy(alpha = 0.48f * alphaShift),
                    Color(0xFF4A148C).copy(alpha = 0.26f * alphaShift),
                    Color.Transparent
                ),
                center = Offset(purpleCx, purpleCy),
                radius = purpleRadius
            ),
            radius = purpleRadius,
            center = Offset(purpleCx, purpleCy)
        )

        // 3. Deep Emerald / Teal Aurora Horizon Plume (center oscillation)
        val greenCx = w * (0.50f + 0.22f * sin(phaseB))
        val greenCy = h * (0.97f + 0.03f * cos(phaseA))
        val greenRadius = maxOf(w, h) * 0.44f * breatheScale
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    Color(0xFF00BFA5).copy(alpha = 0.42f * alphaShift),
                    Color(0xFF004D40).copy(alpha = 0.24f * alphaShift),
                    Color.Transparent
                ),
                center = Offset(greenCx, greenCy),
                radius = greenRadius
            ),
            radius = greenRadius,
            center = Offset(greenCx, greenCy)
        )

        // 4. Sweeping Fluid Ribbon Wave Path across the bottom horizon
        val wavePeakY = h * (0.74f + 0.04f * sin(phaseA + 1.1f))
        val midWaveY = h * (0.80f + 0.04f * cos(phaseB + 0.6f))
        val ribbonPath = Path().apply {
            moveTo(-w * 0.1f, h * 1.05f)
            lineTo(-w * 0.1f, h * 0.86f)
            cubicTo(
                w * 0.25f, wavePeakY,
                w * 0.58f, midWaveY,
                w * 1.1f, h * (0.83f + 0.03f * sin(phaseB))
            )
            lineTo(w * 1.1f, h * 1.05f)
            close()
        }
        drawPath(
            path = ribbonPath,
            brush = Brush.linearGradient(
                colors = listOf(
                    Color(0xFF00E5FF).copy(alpha = 0.22f * alphaShift),
                    Color(0xFF4285F4).copy(alpha = 0.28f * alphaShift),
                    Color(0xFF9C27B0).copy(alpha = 0.22f * alphaShift)
                ),
                start = Offset(0f, h * 0.72f),
                end = Offset(w, h)
            )
        )
    }
}
