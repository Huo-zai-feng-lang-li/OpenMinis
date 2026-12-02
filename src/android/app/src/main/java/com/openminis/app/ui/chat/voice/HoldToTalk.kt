package com.openminis.app.ui.chat.voice

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 按住说话：按住超过系统长按阈值回调 [onStart]，抬起回调 [onStop]。
 *
 * 只观察不消费（`requireUnconsumed = false` + [PointerEventPass.Initial]），
 * 输入框自己的光标、滚动、点选都不受影响；代价是「有文字时长按选词」仍会
 * 发生，所以调用点只在输入框为空时启用（[enabled]）。
 *
 * 按住后手指上滑超过 [cancelSlop] 进入取消区（微信/豆包的同款手势），
 * 期间 [onCancelArmed] 回调 true/false 供 UI 换成「松开取消」的文案；
 * 抬手时若仍在取消区则走 [onCancel]，不产生文字。
 *
 * [enabled] / [onStart] / [onStop] 都走 rememberUpdatedState：识别开始后文字
 * 落进输入框会让 `enabled` 变 false，若把它当 pointerInput 的 key，手势协程
 * 会被重启、`onStop` 永远等不到，麦克风就一直开着。
 */
@Composable
fun Modifier.holdToTalk(
    enabled: Boolean,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onCancel: () -> Unit = {},
    onCancelArmed: (Boolean) -> Unit = {},
    cancelSlop: Dp = 90.dp,
): Modifier {
    val enabledState = rememberUpdatedState(enabled)
    val startState = rememberUpdatedState(onStart)
    val stopState = rememberUpdatedState(onStop)
    val cancelState = rememberUpdatedState(onCancel)
    val armedState = rememberUpdatedState(onCancelArmed)
    val slopState = rememberUpdatedState(cancelSlop)
    return this.pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)

            // 阈值内抬起 = 普通点击；手指离开 touchSlop = 用户在滑动（上滑发送、
            // 拖拽），两者都不该开麦。超时返回 null = 进入按住态。
            val settledEarly = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                var settled = false
                while (!settled) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.firstOrNull { it.id == down.id }
                    settled = change == null ||
                        !change.pressed ||
                        change.isConsumed ||
                        (change.position - down.position).getDistance() > viewConfiguration.touchSlop
                }
                true
            }
            if (settledEarly != null) return@awaitEachGesture
            if (!enabledState.value) return@awaitEachGesture

            startState.value()
            val slopPx = slopState.value.toPx()
            var armed = false
            var up = false
            while (!up) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull { it.id == down.id }
                if (change != null) {
                    // 上滑超过阈值即进入「松手取消」区：只改状态，不打断录音，
                    // 用户滑回来还能继续。
                    val armedNow = change.position.y - down.position.y < -slopPx
                    if (armedNow != armed) {
                        armed = armedNow
                        armedState.value(armedNow)
                    }
                }
                up = event.changes.all { it.changedToUpIgnoreConsumed() }
            }
            if (armed) cancelState.value() else stopState.value()
            armedState.value(false)
        }
    }
}

/** 录音中的呼吸红点：让「正在听」这件事在动画上有个心跳。 */
@Composable
fun PulsingDot(
    color: Color = Color(0xFFE5484D),
    diameter: Dp = 8.dp,
) {
    val transition = rememberInfiniteTransition(label = "holdToTalkDot")
    val scale by transition.animateFloat(
        initialValue = 0.75f,
        targetValue = 1.25f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 600),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "holdToTalkDotScale",
    )
    Box(
        modifier = Modifier
            .size(diameter * scale)
            .background(color, CircleShape),
    )
}

/**
 * 按住说话的整块压条：蓝色渐变底 + 一排细柱波形 + 一行状态文案。
 *
 * 柱高取 [levels]（SDK 每 20ms 回传的音量，已归一化到 0..1）；安静时用一条
 * 缓慢流动的正弦波撑住画面，否则「没声音 = 一排死点」，看起来像卡住。
 */
@Composable
fun VoiceHoldBanner(
    text: String,
    levels: List<Float>,
    modifier: Modifier = Modifier,
) {
    val transition = rememberInfiniteTransition(label = "voiceHoldBanner")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = (2 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1800, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "voiceHoldBannerPhase",
    )
    val silent = levels.none { it > 0.02f }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(20.dp))
            .background(
                Brush.verticalGradient(
                    listOf(
                        Color(0xFF4FB2FF).copy(alpha = 0.96f),
                        Color(0xFF0A5BFF).copy(alpha = 0.92f),
                    ),
                ),
            ),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = text,
                color = Color.White.copy(alpha = 0.92f),
                fontSize = 12.sp,
                maxLines = 1,
            )
            Spacer(modifier = Modifier.height(10.dp))
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(34.dp),
            ) {
                val count = 56
                val slot = size.width / count
                val barWidth = (slot * 0.34f).coerceAtLeast(1.5f)
                val minHeight = 3.dp.toPx()
                for (i in 0 until count) {
                    val idx = if (levels.isEmpty()) {
                        0
                    } else {
                        (i * levels.size / count).coerceIn(0, levels.lastIndex)
                    }
                    val raw = levels.getOrElse(idx) { 0f }.coerceIn(0f, 1f)
                    val wobble = if (silent) {
                        0.18f + 0.14f * sin(i * 0.55f + phase)
                    } else {
                        0f
                    }
                    val level = maxOf(raw, wobble).coerceIn(0f, 1f)
                    val barHeight = minHeight + level * (size.height - minHeight)
                    val x = i * slot + (slot - barWidth) / 2f
                    drawRoundRect(
                        color = Color.White.copy(alpha = 0.9f),
                        topLeft = Offset(x, (size.height - barHeight) / 2f),
                        size = Size(barWidth, barHeight),
                        cornerRadius = CornerRadius(barWidth / 2f, barWidth / 2f),
                    )
                }
            }
        }
    }
}
