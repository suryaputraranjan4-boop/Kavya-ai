package com.example.ui.components

import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.example.ui.theme.*
import kotlin.math.cos
import kotlin.math.sin

enum class AssistantActivityState {
    IDLE, UNDERSTANDING, THINKING, EXECUTING, RESPONDING, ERROR
}

@Composable
fun KavyaAssistantOrb(
    state: AssistantActivityState,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    baseSize: Dp = 150.dp,
    micLevel: Float = 0f,
    isListeningLive: Boolean = false
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()

    val pressScale by animateFloatAsState(
        targetValue = if (isPressed) 0.93f else 1f,
        animationSpec = spring(stiffness = Spring.StiffnessMedium),
        label = "PressScale"
    )

    val animatedMicLevel by animateFloatAsState(
        targetValue = micLevel.coerceIn(0f, 1f),
        animationSpec = tween(durationMillis = 90, easing = LinearEasing),
        label = "MicLevel"
    )

    val infiniteTransition = rememberInfiniteTransition(label = "OrbLoop")

    val idleBreath by infiniteTransition.animateFloat(
        initialValue = 0.985f,
        targetValue = 1.015f,
        animationSpec = infiniteRepeatable(
            animation = tween(3200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "IdleBreath"
    )

    val respondingFloatY by infiniteTransition.animateFloat(
        initialValue = -4f,
        targetValue = 4f,
        animationSpec = infiniteRepeatable(
            animation = tween(2200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "RespondingFloatY"
    )

    val respondingPulse by infiniteTransition.animateFloat(
        initialValue = 1.01f,
        targetValue = 1.08f,
        animationSpec = infiniteRepeatable(
            animation = tween(1400, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "RespondingPulse"
    )

    val wavePhase by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 2f * Math.PI.toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(1800, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "WavePhase"
    )

    val spinAngle by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(1600, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "ThinkSpin"
    )

    val baseScaleTarget = when (state) {
        AssistantActivityState.IDLE -> 1.0f
        AssistantActivityState.UNDERSTANDING -> 1.03f
        AssistantActivityState.THINKING -> 1.04f
        AssistantActivityState.EXECUTING -> 1.05f
        AssistantActivityState.RESPONDING -> 1.08f
        AssistantActivityState.ERROR -> 1.0f
    }

    val stateScale by animateFloatAsState(
        targetValue = baseScaleTarget,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessLow),
        label = "StateScale"
    )

    val micScaleBoost = if (isListeningLive) (1f + animatedMicLevel * 0.08f) else 1f
    val finalScale = when (state) {
        AssistantActivityState.IDLE -> stateScale * idleBreath * pressScale
        AssistantActivityState.RESPONDING -> stateScale * respondingPulse * pressScale
        AssistantActivityState.THINKING -> stateScale * idleBreath * pressScale
        else -> stateScale * micScaleBoost * pressScale
    }

    val offsetY = if (state == AssistantActivityState.RESPONDING) respondingFloatY else 0f

    val glowColor = when (state) {
        AssistantActivityState.IDLE -> Primary.copy(alpha = 0.20f)
        AssistantActivityState.UNDERSTANDING -> PrimaryLight.copy(alpha = 0.34f + animatedMicLevel * 0.16f)
        AssistantActivityState.THINKING -> AccentCyan.copy(alpha = 0.34f)
        AssistantActivityState.EXECUTING -> SuccessGreen.copy(alpha = 0.34f)
        AssistantActivityState.RESPONDING -> PrimaryLight.copy(alpha = 0.44f)
        AssistantActivityState.ERROR -> Error.copy(alpha = 0.32f)
    }

    val gradientColors = when (state) {
        AssistantActivityState.IDLE -> listOf(Primary, PrimaryLight, Secondary)
        AssistantActivityState.UNDERSTANDING -> listOf(PrimaryLight, AccentCyan, Primary)
        AssistantActivityState.THINKING -> listOf(AccentCyan, Secondary, PrimaryLight)
        AssistantActivityState.EXECUTING -> listOf(SuccessGreen, AccentCyan, Primary)
        AssistantActivityState.RESPONDING -> listOf(Primary, PrimaryLight, AccentPurpleLight, Primary)
        AssistantActivityState.ERROR -> listOf(Error, Color(0xFFFF7A70))
    }

    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .offset(y = offsetY.dp)
            .size(baseSize + 44.dp)
            .scale(finalScale)
            .clickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick
            )
    ) {
        // Outer Ambient Radial Glow Halo
        Canvas(modifier = Modifier.size(baseSize + 40.dp)) {
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        glowColor,
                        glowColor.copy(alpha = glowColor.alpha * 0.35f),
                        Color.Transparent
                    ),
                    center = center,
                    radius = size.minDimension / 2f
                ),
                radius = size.minDimension / 2f,
                center = center
            )
        }

        // Animated ring when actively responding or live listening
        if (state == AssistantActivityState.RESPONDING || isListeningLive) {
            Canvas(modifier = Modifier.size(baseSize + 24.dp)) {
                val c = center
                val baseRadius = (size.minDimension / 2f) - 8f
                val waveAmp = if (state == AssistantActivityState.RESPONDING) {
                    5.5f
                } else {
                    2.5f + animatedMicLevel * 8.5f
                }
                val path = Path()
                val steps = 72
                for (i in 0..steps) {
                    val angle = (i.toFloat() / steps) * 2f * Math.PI.toFloat()
                    val wave = sin(angle * 6f + wavePhase) * waveAmp
                    val r = baseRadius + wave
                    val x = c.x + r * cos(angle)
                    val y = c.y + r * sin(angle)
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                path.close()
                drawPath(
                    path = path,
                    brush = Brush.sweepGradient(gradientColors),
                    style = Stroke(width = 2.4f, cap = StrokeCap.Round),
                    alpha = if (state == AssistantActivityState.RESPONDING) 0.85f else (0.55f + animatedMicLevel * 0.4f)
                )
            }
        }

        // Frosted Glass Sphere
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(baseSize)
                .shadow(
                    elevation = 16.dp,
                    shape = CircleShape,
                    ambientColor = Primary.copy(alpha = 0.25f),
                    spotColor = Color(0x80000000)
                )
                .clip(CircleShape)
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color(0xEB22293A),
                            Color(0xF0121621)
                        )
                    )
                )
                .border(
                    width = 1.4.dp,
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            Color(0x75FFFFFF),
                            PrimaryLight.copy(alpha = if (state == AssistantActivityState.IDLE) 0.35f else 0.72f),
                            Color(0x1CFFFFFF)
                        )
                    ),
                    shape = CircleShape
                )
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            (if (state == AssistantActivityState.ERROR) Error else PrimaryLight).copy(alpha = 0.24f),
                            Color.Transparent
                        ),
                        center = Offset(w * 0.34f, h * 0.28f),
                        radius = w * 0.78f
                    )
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(Color(0x42FFFFFF), Color.Transparent),
                        center = Offset(w * 0.32f, h * 0.22f),
                        radius = w * 0.42f
                    )
                )
            }

            when (state) {
                AssistantActivityState.THINKING, AssistantActivityState.EXECUTING, AssistantActivityState.RESPONDING -> {
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .rotate(spinAngle)
                            .clip(CircleShape)
                            .border(
                                width = 2.5.dp,
                                brush = Brush.sweepGradient(listOf(PrimaryLight, AccentCyan, Color.Transparent)),
                                shape = CircleShape
                            )
                    )
                }
                else -> {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(44.dp)
                            .clip(CircleShape)
                            .background(Color(0x1AFFFFFF))
                            .border(1.dp, Color(0x2BFFFFFF), CircleShape)
                    ) {
                        Icon(
                            imageVector = Icons.Default.AutoAwesome,
                            contentDescription = "Kavya Assistant Status",
                            tint = TextPrimary,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
            }
        }
    }
}
