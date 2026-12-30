package io.github.juwanhwang.autoqqpet.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.github.juwanhwang.autoqqpet.ui.theme.Aevum
import io.github.juwanhwang.autoqqpet.ui.theme.AevumType
import io.github.juwanhwang.autoqqpet.ui.theme.Motion
import io.github.juwanhwang.autoqqpet.ui.theme.Radius
import io.github.juwanhwang.autoqqpet.ui.theme.Space
import io.github.juwanhwang.autoqqpet.ui.theme.reducedMotion
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween

/** 一个弹窗要说的全部内容。界面状态里只存它，渲染统一走 [AevumDialogHost]。 */
data class DialogSpec(
    val title: String,
    val message: String,
    val confirm: String,
    val onConfirm: (() -> Unit)? = null,
    val dismiss: String? = null,
    val onDismiss: (() -> Unit)? = null,
    val danger: Boolean = false,
    /** false = 只能二选一（点外面/返回键不关）。 */
    val cancelable: Boolean = true,
)

/**
 * 弹窗：从 92% 弹簧放大进场。按钮纵向排列（中文按钮文字长短不一，横排容易挤）。
 */
@Composable
fun AevumDialogHost(spec: DialogSpec?, onClose: () -> Unit) {
    if (spec == null) return
    Dialog(
        onDismissRequest = {
            if (spec.cancelable) {
                spec.onDismiss?.invoke()
                onClose()
            }
        },
        properties = DialogProperties(dismissOnBackPress = spec.cancelable, dismissOnClickOutside = spec.cancelable),
    ) {
        PopIn {
            Column(
                Modifier
                    .widthIn(max = 420.dp)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Radius.xl))
                    .background(Aevum.colors.surfaceRaised)
                    .padding(Space.xxl),
            ) {
                Text(spec.title, style = AevumType.title, color = Aevum.colors.ink, modifier = Modifier.semantics { heading() })
                if (spec.message.isNotBlank()) {
                    Spacer(Modifier.height(Space.sm))
                    Text(spec.message, style = AevumType.body, color = Aevum.colors.inkMuted)
                }
                Spacer(Modifier.height(Space.xxl))
                AevumButton(
                    spec.confirm,
                    onClick = {
                        onClose()
                        spec.onConfirm?.invoke()
                    },
                    tone = if (spec.danger) ButtonTone.DANGER else ButtonTone.PRIMARY,
                )
                if (spec.dismiss != null) {
                    Spacer(Modifier.height(Space.sm))
                    AevumButton(
                        spec.dismiss,
                        onClick = {
                            onClose()
                            spec.onDismiss?.invoke()
                        },
                        tone = ButtonTone.SECONDARY,
                    )
                }
            }
        }
    }
}

/** 正在进行（采集诊断等）：转圈 + 一句话。不可取消，结束由调用方关闭。 */
@Composable
fun BusyDialog(text: String?) {
    if (text == null) return
    Dialog(onDismissRequest = {}, properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false)) {
        PopIn {
            Row(
                Modifier
                    .clip(RoundedCornerShape(Radius.lg))
                    .background(Aevum.colors.surfaceRaised)
                    .padding(horizontal = Space.xxl, vertical = Space.xl)
                    .semantics { liveRegion = LiveRegionMode.Polite },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ProgressRing(null, Aevum.colors.accent, Modifier.size(28.dp), stroke = 3.5.dp)
                Spacer(Modifier.width(Space.lg))
                Text(text, style = AevumType.bodyStrong, color = Aevum.colors.ink)
            }
        }
    }
}

@Composable
private fun PopIn(content: @Composable () -> Unit) {
    val reduced = reducedMotion
    val p = remember { Animatable(if (reduced) 1f else 0f) }
    LaunchedEffect(Unit) {
        if (!reduced) p.animateTo(1f, spring(dampingRatio = 0.72f, stiffness = 520f))
    }
    val a = remember { Animatable(if (reduced) 1f else 0f) }
    LaunchedEffect(Unit) {
        if (!reduced) a.animateTo(1f, tween(Motion.SHORT))
    }
    Box(
        Modifier.graphicsLayer {
            val s = 0.92f + 0.08f * p.value
            scaleX = s; scaleY = s
            alpha = a.value
        },
    ) { content() }
}

/**
 * 底部面板（选择器、向导）。圆角 32dp，自带拖拽把手，内容区处理导航栏留白。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AevumSheet(
    onDismiss: () -> Unit,
    title: String? = null,
    subtitle: String? = null,
    sheetGesturesEnabled: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    // 静态屏幕高度封顶（替代 ModalBottomSheet 内的 BoxWithConstraints）：
    // 彻底消除平板/横屏/长列表场景下面板测量高度与 AnchoredDraggable 锚点反复互抢导致的“反复横跳”抽搐；
    // 常规手机/平板（≥700dp）按 84% 留足顶部状态栏与挖孔安全区，小屏/分屏（<700dp）放宽至 92% 避免挤压可滚列表与底部按钮。
    val screenH = LocalConfiguration.current.screenHeightDp.dp
    val maxSheetHeight = (if (screenH >= 700.dp) screenH * 0.84f else screenH * 0.92f).coerceAtLeast(280.dp)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = state,
        sheetGesturesEnabled = sheetGesturesEnabled,
        shape = RoundedCornerShape(topStart = Radius.sheet, topEnd = Radius.sheet),
        containerColor = Aevum.colors.surfaceRaised,
        scrimColor = Aevum.colors.scrim,
        dragHandle = if (sheetGesturesEnabled) {
            {
                Box(
                    Modifier
                        .padding(top = Space.md, bottom = Space.sm)
                        .size(width = 36.dp, height = 4.dp)
                        .clip(RoundedCornerShape(50))
                        .background(Aevum.colors.lineStrong),
                )
            }
        } else null,
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = maxSheetHeight)
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = Space.xl)
                .padding(top = if (sheetGesturesEnabled) 0.dp else Space.md, bottom = Space.xl),
            verticalArrangement = Arrangement.Top,
        ) {
            if (title != null) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(title, style = AevumType.headline, color = Aevum.colors.ink, modifier = Modifier.semantics { heading() })
                        if (subtitle != null) {
                            Spacer(Modifier.height(Space.xs))
                            Text(subtitle, style = AevumType.caption, color = Aevum.colors.inkMuted)
                        }
                    }
                    if (!sheetGesturesEnabled) {
                        Spacer(Modifier.width(Space.sm))
                        IconButtonCircle(Glyphs.Close, "关闭面板", onDismiss, size = 32.dp)
                    }
                }
                Spacer(Modifier.height(if (sheetGesturesEnabled) Space.lg else Space.md))
            }
            content()
        }
    }
}
