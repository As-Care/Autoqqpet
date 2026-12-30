package io.github.juwanhwang.autoqqpet.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.juwanhwang.autoqqpet.BuildConfig
import io.github.juwanhwang.autoqqpet.ui.UpdateChecker
import io.github.juwanhwang.autoqqpet.ui.components.AevumButton
import io.github.juwanhwang.autoqqpet.ui.components.AevumSheet
import io.github.juwanhwang.autoqqpet.ui.components.ButtonTone
import io.github.juwanhwang.autoqqpet.ui.components.Glyphs
import io.github.juwanhwang.autoqqpet.ui.theme.Aevum
import io.github.juwanhwang.autoqqpet.ui.theme.AevumType
import io.github.juwanhwang.autoqqpet.ui.theme.Radius
import io.github.juwanhwang.autoqqpet.ui.theme.Space
import io.github.juwanhwang.autoqqpet.ui.theme.rememberHaptics
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 应用内版本更新底抽屉（主页左上角胶囊与关于页共用）：
 * - 展示新版本号、体积与更新说明；
 * - 支持一键流式下载 APK（校验文件头、体积、SHA-256 与包名一致性）并直接唤起系统安装器或 Root 静默覆盖安装；
 * - 全程仅在弹窗内展示进度，不发任何额外系统通知。
 */
@Composable
internal fun UpdateSheet(
    info: UpdateChecker.ReleaseInfo,
    onDismiss: () -> Unit,
    onNote: (String) -> Unit,
) {
    val c = Aevum.colors
    val context = LocalContext.current
    val haptics = rememberHaptics()
    var downloading by remember(info.tag) { mutableStateOf(false) }
    var rootInstalling by remember(info.tag) { mutableStateOf(false) }
    var downloaded by remember(info.tag) { mutableLongStateOf(0L) }
    var total by remember(info.tag) { mutableLongStateOf(info.apkSize) }
    var downloadedFile by remember(info.tag) {
        val f = UpdateChecker.cachedApkFile(context, info)
        mutableStateOf(if (f.isFile && UpdateChecker.verifyApkFile(context, f, info) == null) f else null)
    }
    var errorText by remember(info.tag) { mutableStateOf<String?>(null) }
    val cancelFlag = remember(info.tag) { AtomicBoolean(false) }

    DisposableEffect(info.tag) {
        onDispose { cancelFlag.set(true) }
    }

    fun startDownload(autoLaunchInstaller: Boolean) {
        if (downloading || rootInstalling) return
        errorText = null
        cancelFlag.set(false)
        downloading = true
        downloaded = 0L
        total = info.apkSize
        UpdateChecker.downloadApkAsync(
            ctx = context,
            info = info,
            cancelFlag = cancelFlag,
            onProgress = { d, t ->
                downloaded = d
                if (t > 0L) total = t
            },
            onComplete = { file, err ->
                downloading = false
                if (file != null) {
                    downloadedFile = file
                    haptics.confirm()
                    if (autoLaunchInstaller) {
                        if (!UpdateChecker.installViaSystem(context, file)) {
                            errorText = "无法唤起系统安装器，请尝试「Root 静默安装」或改用浏览器下载"
                        }
                    }
                } else if (err != null) {
                    errorText = err
                }
            },
        )
    }

    AevumSheet(
        onDismiss = {
            cancelFlag.set(true)
            onDismiss()
        },
        sheetGesturesEnabled = false,
        title = "发现新版本 ${info.tag}",
        subtitle = buildString {
            append("当前 v${BuildConfig.VERSION_NAME}")
            if (info.apkSize > 0L) append(" · 安装包 ${formatMb(info.apkSize)}")
            if (info.apkSha256.length == 64) append(" · 支持 SHA-256 校验")
        },
    ) {
        if (info.notes.isNotBlank()) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = 180.dp)
                    .clip(RoundedCornerShape(Radius.md))
                    .background(c.sunken)
                    .verticalScroll(rememberScrollState())
                    .padding(Space.md),
            ) {
                Text(info.notes, style = AevumType.caption, color = c.ink)
            }
            Spacer(Modifier.height(Space.md))
        }

        if (downloading) {
            val fraction = if (total > 0L) (downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
            val pct = (fraction * 100f).toInt()
            Text(
                if (total > 0L) "正在下载：${formatMb(downloaded)} / ${formatMb(total)}（$pct%）"
                else "正在下载：${formatMb(downloaded)}…",
                style = AevumType.caption,
                color = c.inkMuted,
            )
            Spacer(Modifier.height(Space.xs))
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(8.dp)
                    .clip(RoundedCornerShape(50))
                    .background(c.sunken),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(if (total > 0L) fraction else 0.35f)
                        .height(8.dp)
                        .clip(RoundedCornerShape(50))
                        .background(c.accent),
                )
            }
            Spacer(Modifier.height(Space.md))
            AevumButton(
                "取消下载",
                tone = ButtonTone.SECONDARY,
                onClick = { cancelFlag.set(true) },
            )
        } else if (downloadedFile != null) {
            val file: File = downloadedFile!!
            Text("安装包已就绪并校验通过：${file.name}", style = AevumType.caption, color = c.success)
            Spacer(Modifier.height(Space.md))
            AevumButton(
                "立即安装",
                glyph = Glyphs.ArrowUp,
                enabled = !rootInstalling,
                onClick = {
                    haptics.confirm()
                    if (!UpdateChecker.installViaSystem(context, file)) {
                        errorText = "无法唤起系统安装器，请尝试下方的「Root 静默安装」"
                    }
                },
            )
            Spacer(Modifier.height(Space.sm))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                AevumButton(
                    if (rootInstalling) "Root 安装中…" else "Root 静默安装",
                    tone = ButtonTone.SECONDARY,
                    enabled = !rootInstalling,
                    onClick = {
                        haptics.confirm()
                        errorText = null
                        rootInstalling = true
                        UpdateChecker.installViaRootAsync(file) { ok, msg ->
                            rootInstalling = false
                            if (ok) {
                                onNote(msg)
                                onDismiss()
                            } else {
                                errorText = msg
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
                AevumButton(
                    "浏览器打开",
                    tone = ButtonTone.GHOST,
                    enabled = !rootInstalling,
                    onClick = { open(context, info.url) },
                    modifier = Modifier.weight(0.85f),
                )
            }
        } else {
            AevumButton(
                "一键下载并安装",
                glyph = Glyphs.Download,
                onClick = { startDownload(autoLaunchInstaller = true) },
            )
            Spacer(Modifier.height(Space.sm))
            Row(horizontalArrangement = Arrangement.spacedBy(Space.sm)) {
                AevumButton(
                    "去 GitHub 浏览器打开",
                    glyph = Glyphs.External,
                    tone = ButtonTone.SECONDARY,
                    onClick = { open(context, info.url) },
                    modifier = Modifier.weight(1f),
                )
                AevumButton(
                    "稍后",
                    tone = ButtonTone.GHOST,
                    onClick = onDismiss,
                )
            }
        }

        errorText?.let { err ->
            Spacer(Modifier.height(Space.sm))
            Text(err, style = AevumType.caption, color = c.danger)
        }
    }
}

private fun formatMb(bytes: Long): String = "%.2f MB".format(bytes / (1024.0 * 1024.0))
