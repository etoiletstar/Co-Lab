package com.colab.spatial.content

import androidx.compose.animation.core.*
import androidx.compose.foundation.Image
import android.graphics.RuntimeShader
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Shader
import androidx.compose.foundation.Canvas
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.layout.ContentScale
import com.colab.spatial.R
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import com.colab.spatial.data.TeamSettings
import com.colab.spatial.data.WorkspaceStore
import kotlin.math.sqrt

/**
 * "团队账号" login/register screen. The Figma file only has the entry frame, so this follows its style
 * (frosted glass panel, blue/green mascot pair, dark pill controls) and adds two mascots whose eyes
 * follow the pointer (the gaze reticle / cursor) in stage coordinates.
 */
@Composable
internal fun LoginScreen(store: WorkspaceStore, onLocal: () -> Unit) {
    val density = LocalDensity.current.density
    var pointer by remember { mutableStateOf<Offset?>(null) }

    // Parent tracks the pointer on the Initial pass, so it never steals input from the form.
    Box(Modifier.fillMaxSize().pointerInput(density) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull() ?: continue
                pointer = if (event.type == PointerEventType.Exit) null else change.position / density
            }
        }
    }) {
        Column(
            Modifier.offset(660.dp, 150.dp).width(600.dp).heightIn(max = 780.dp)
                .glass(57).verticalScroll(rememberScrollState())
                .padding(horizontal = 42.dp, vertical = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(Modifier.fillMaxWidth().height(168.dp)) {
                LoginArtwork(pointer, Modifier.align(Alignment.TopEnd).size(252.dp, 168.dp))
            }
            DText("团队账号", 28, bold = true)
            DText("登录后与团队成员共享项目与房间", 14, alpha = 0.62f)
            TeamLoginFields(store, onLocal)
        }
    }
}
@Composable
private fun LoginArtwork(pointer: Offset?, modifier: Modifier) {
    val target = pointer?.let {
        val delta = it - Offset(1138f, 260f)
        delta / delta.getDistance().coerceAtLeast(180f)
    } ?: Offset.Zero
    val look by animateOffsetAsState(target,
        spring(dampingRatio = 0.85f, stiffness = 220f), label = "artworkGaze")
    // Displace the original white eyes, with a smooth transition into surrounding face pixels.
    val shader = remember { RuntimeShader("""
        uniform shader artwork;
        uniform float2 dimensions;
        uniform float2 gaze;
        float eye(float2 p, float2 c, float2 r) {
            return 1.0 - smoothstep(0.65, 1.0, length((p-c)/r));
        }
        half4 main(float2 xy) {
            float2 p = xy / dimensions * float2(1536.0,1024.0);
            float2 shift = gaze * float2(13.0,16.0);
            float w = max(max(
                eye(p,float2(648.0,340.0)+shift,float2(78.0,105.0)),
                eye(p,float2(770.0,378.0)+shift,float2(74.0,105.0))),
                max(eye(p,float2(1008.0,580.0)+shift,float2(53.0,87.0)),
                eye(p,float2(1106.0,568.0)+shift,float2(53.0,87.0))));
            return artwork.eval((p-shift*w)/float2(1536.0,1024.0)*dimensions);
        }
    """.trimIndent()) }
    val resources = LocalContext.current.resources
    val bitmap = remember(resources) {
        BitmapFactory.decodeResource(resources, R.drawable.welcome_hero,
            BitmapFactory.Options().apply { inScaled = false })
    }
    val brush = remember(shader, bitmap) {
        shader.setInputShader("artwork",
            BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP))
        shader.setFloatUniform("dimensions", bitmap.width.toFloat(), bitmap.height.toFloat())
        ShaderBrush(shader)
    }
    Canvas(modifier) {
        shader.setFloatUniform("gaze", look.x, look.y)
        scale(size.width / bitmap.width, size.height / bitmap.height, pivot = Offset.Zero) {
            drawRect(brush, size = androidx.compose.ui.geometry.Size(
                bitmap.width.toFloat(), bitmap.height.toFloat()))
        }
    }
}