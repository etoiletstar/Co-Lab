package com.colab.spatial.content

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.colab.spatial.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

private val haloBlue  = Color(0xFF3B72FF)
private val haloGreen = Color(0xFF43CF7C)

// Darker pill for welcome buttons — matches the reference mockup's near-black pills
private val WelcomeBtn = Color.Black.copy(alpha = 0.58f)

/**
 * Welcome / entry frame — two-column layout:
 *   Left (~40 %): brand text + two entry buttons
 *   Right (~60 %): large hero mascot artwork with orbiting comets + breathing glow
 *
 * Panel: 1434 × 755 dp at stage (243, 163).
 */
@Composable
fun WelcomeScreen(onTeamLogin: () -> Unit, onPersonalLogin: () -> Unit) {
    val hero     = remember { Animatable(0f) }
    val textAnim = remember { Animatable(0f) }
    val button   = remember { Animatable(0f) }

    LaunchedEffect(Unit) {
        launch { hero.animateTo(1f, spring(dampingRatio = 0.42f, stiffness = 70f)) }
        delay(600)
        launch { textAnim.animateTo(1f, tween(700, easing = FastOutSlowInEasing)) }
        delay(500)
        button.animateTo(1f, tween(600, easing = FastOutSlowInEasing))
    }

    val loop  = rememberInfiniteTransition(label = "welcome")
    val orbit by loop.animateFloat(0f, 1f,
        infiniteRepeatable(tween(7000, easing = LinearEasing)), label = "orbit")
    val bob   by loop.animateFloat(-1f, 1f,
        infiniteRepeatable(tween(3200, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "bob")
    val pulse by loop.animateFloat(0f, 1f,
        infiniteRepeatable(tween(2400, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "pulse")

    // Panel: x=243 y=163 w=1434 h=755  →  right edge 1677, bottom 918
    // Right-column mascot centre ≈ stage (1240, 497)
    // Left-column content: stage x 290–670 (380 dp wide)

    GlassPanel(243, 163, 1434, 755, 57) {

        // ── Glow + shockwave + comets (around right-column mascot) ───────────────
        // Canvas anchored at stage (790, 160), size 820 × 680
        // Mascot centre inside this canvas: (1240−790, 497−160) = (450, 337) dp
        Canvas(Modifier.at(790, 160, 820, 680)) {
            val u  = 1.dp.toPx()
            val c  = Offset(450f * u, (337f + bob * 10f) * u)
            val ap = hero.value.coerceIn(0f, 1f)

            // Breathing brand halos
            val r  = (280f + 28f * pulse) * u
            drawCircle(
                Brush.radialGradient(listOf(haloBlue.copy(alpha = 0.36f * ap), Color.Transparent),
                    c + Offset(-60f * u, -20f * u), r),
                r, c + Offset(-60f * u, -20f * u))
            val r2 = (200f + 18f * (1f - pulse)) * u
            drawCircle(
                Brush.radialGradient(listOf(haloGreen.copy(alpha = 0.30f * ap), Color.Transparent),
                    c + Offset(100f * u, 40f * u), r2),
                r2, c + Offset(100f * u, 40f * u))

            // One-off shockwave rings on mascot pop-in
            for (k in 0..1) {
                val p = ((hero.value - k * 0.12f) / 0.75f).coerceIn(0f, 1f)
                if (p in 0.001f..0.999f)
                    drawCircle(Color.White.copy(alpha = (1f - p) * 0.50f),
                        (60f + 380f * p) * u, c, style = Stroke(width = (4f - 3f * p) * u))
            }

            // Three comets on a tilted ellipse
            val a    = 310f * u
            val b    = 120f * u
            val tilt = (-12f * PI / 180f).toFloat()
            val cols = listOf(Color.White, haloBlue, haloGreen)
            for (i in 0..2) {
                for (t in 0..9) {
                    val ang = ((orbit + i / 3f - t * 0.006f) * 2f * PI).toFloat()
                    val ex  = a * cos(ang)
                    val ey  = b * sin(ang)
                    val x   = c.x + ex * cos(tilt) - ey * sin(tilt)
                    val y   = c.y + ex * sin(tilt) + ey * cos(tilt)
                    val fd  = (1f - t / 10f) * ap
                    drawCircle(cols[i].copy(alpha = 0.55f * fd), (9f - t * 0.6f) * u, Offset(x, y))
                    if (t == 0) drawCircle(cols[i].copy(alpha = 0.25f * fd), 18f * u, Offset(x, y))
                }
            }
        }

        // ── Large hero mascot — right column, vertically centred in panel ────────
        // Panel h=755; mascot h=460 → top y = 163 + (755−460)/2 = 310
        Image(
            painterResource(R.drawable.welcome_hero),
            "Co-Lab Spatial mascots",
            Modifier.at(900, 310, 710, 460).graphicsLayer {
                val s = (0.45f + 0.55f * hero.value) * (1f + 0.016f * pulse)
                scaleX = s; scaleY = s
                rotationZ    = (1f - hero.value) * -10f
                translationY = bob * 10f * density
                alpha = hero.value.coerceIn(0f, 1f)
            },
            contentScale = ContentScale.Fit
        )

        // ── Left content column ──────────────────────────────────────────────────
        // Vertically centred cluster: title (~120 dp) + gap + buttons (62 dp) + gap
        // Cluster height ≈ 300 dp → top y = 163 + (755−300)/2 = 390
        Column(
            Modifier
                .offset(290.dp, 345.dp)
                .graphicsLayer {
                    alpha        = textAnim.value.coerceIn(0f, 1f)
                    translationY = (1f - min(textAnim.value, 1f)) * 30f * density
                }
        ) {
            DText("Welcome to", 44)
            Row {
                DText("Co-Lab", 44, bold = true)
                DText(" Spatial", 44)
            }
            Spacer(Modifier.height(10.dp))
            DText("AI-native Spatial Collaboration", 17, alpha = 0.60f)
        }

        // ── Entry buttons ────────────────────────────────────────────────────────
        val btnAlpha = button.value.coerceIn(0f, 1f)
        val btnScale = 0.85f + 0.15f * min(button.value, 1f)
        Row(
            Modifier
                .offset(290.dp, 790.dp)
                .graphicsLayer { alpha = btnAlpha; scaleX = btnScale; scaleY = btnScale },
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Box(
                Modifier
                    .size(220.dp, 64.dp)
                    .glass(32, fill = WelcomeBtn)
                    .clickable(onClick = onTeamLogin)
                    .testTag("团队登录"),
                contentAlignment = Alignment.Center
            ) { DText("团队登录", 19, bold = true) }

            Box(
                Modifier
                    .size(220.dp, 64.dp)
                    .glass(32, fill = WelcomeBtn)
                    .clickable(onClick = onPersonalLogin)
                    .testTag("个人登录"),
                contentAlignment = Alignment.Center
            ) { DText("个人登录", 19, bold = true) }
        }
    }
}
