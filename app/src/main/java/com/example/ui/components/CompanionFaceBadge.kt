package com.example.ui.components

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.ai.EnginePhase

/**
 * Lightweight state-reactive companion visor icon that reflects inference phase
 * without impacting CPU/GPU budget during local LLM decoding.
 */
@Composable
fun CompanionFaceBadge(
    phase: EnginePhase,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp
) {
    val transition = rememberInfiniteTransition(label = "companion_blink")
    val pulse by transition.animateFloat(
        initialValue = 0.75f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = if (phase == EnginePhase.GENERATING) 420 else 1600),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse"
    )

    val frameColor = MaterialTheme.colorScheme.surfaceVariant
    val eyeColor = when (phase) {
        EnginePhase.READY -> MaterialTheme.colorScheme.primary
        EnginePhase.GENERATING -> MaterialTheme.colorScheme.secondary
        EnginePhase.LOADING -> MaterialTheme.colorScheme.tertiary
        EnginePhase.ERROR -> MaterialTheme.colorScheme.error
        EnginePhase.UNLOADED -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f)
    }

    Canvas(
        modifier = modifier
            .size(size)
            .semantics { contentDescription = "Companion status: ${phase.name}" }
    ) {
        val w = this.size.width
        val h = this.size.height

        // Visor shell
        drawRoundRect(
            color = frameColor,
            topLeft = Offset(0f, h * 0.1f),
            size = Size(w, h * 0.8f),
            cornerRadius = CornerRadius(w * 0.28f, w * 0.28f)
        )

        // Left & right eyes
        val eyeY = h * 0.42f
        val eyeRadius = w * 0.09f * (if (phase == EnginePhase.GENERATING) pulse else 1f)
        if (phase == EnginePhase.UNLOADED) {
            // Sleeping eyes
            drawLine(
                color = eyeColor,
                start = Offset(w * 0.24f, eyeY),
                end = Offset(w * 0.40f, eyeY),
                strokeWidth = w * 0.07f
            )
            drawLine(
                color = eyeColor,
                start = Offset(w * 0.60f, eyeY),
                end = Offset(w * 0.76f, eyeY),
                strokeWidth = w * 0.07f
            )
        } else {
            drawCircle(color = eyeColor, radius = eyeRadius, center = Offset(w * 0.32f, eyeY))
            drawCircle(
                color = if (phase == EnginePhase.READY) Color(0xFF34D399) else eyeColor,
                radius = eyeRadius,
                center = Offset(w * 0.68f, eyeY)
            )
        }

        // Mouth / status bar
        val mouthWidth = if (phase == EnginePhase.GENERATING) w * 0.28f * pulse else w * 0.34f
        drawRoundRect(
            color = eyeColor.copy(alpha = 0.85f),
            topLeft = Offset((w - mouthWidth) / 2f, h * 0.64f),
            size = Size(mouthWidth, h * 0.08f),
            cornerRadius = CornerRadius(w * 0.04f, w * 0.04f)
        )
    }
}
