package com.openminis.app.ui.chat.voice

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 按住说话：按住超过系统长按阈值回调 [onStart]，抬起回调 [onStop]。
 *
 * 只观察不消费（`requireUnconsumed = false` + [PointerEventPass.Initial]），
 * 输入框自己的光标、滚动、点选都不受影响；代价是「有文字时长按选词」仍会
 * 发生，所以调用点只在输入框为空时启用（[enabled]）。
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
): Modifier {
    val enabledState = rememberUpdatedState(enabled)
    val startState = rememberUpdatedState(onStart)
    val stopState = rememberUpdatedState(onStop)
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
            var up = false
            while (!up) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                up = event.changes.all { it.changedToUpIgnoreConsumed() }
            }
            stopState.value()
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
