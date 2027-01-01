package com.singcomfy.app.recorder

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

@Composable
internal fun CameraStudioControls(fx: CameraSettings, change: (CameraSettings) -> Unit) {
    var fine by remember { mutableStateOf(false) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) change(fx.copy(scene = CameraScene.Replace, media = uri))
    }
    @Composable fun amount(label: String, value: Float, set: (Float) -> CameraSettings) {
        Column {
            Text(label + " · " + (value * 100).roundToInt() + "%", style = MaterialTheme.typography.labelLarge)
            Slider(value = value, onValueChange = { change(set(it)) })
        }
    }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        CameraLook.entries.forEach { look ->
            FilterChip(fx.look == look, { change(fx.copy(look = look)) }, { Text(look.name) })
        }
    }
    if (fx.look != CameraLook.Original) amount("滤镜强度", fx.strength) { fx.copy(strength = it) }
    amount("美颜", fx.beauty) { fx.copy(beauty = it) }
    if (fx.beauty > 0) {
        TextButton(onClick = { fine = !fine }) { Text(if (fine) "隐藏精细调整" else "精细调整美颜") }
        if (fine) {
            amount("磨皮", fx.smooth) { fx.copy(smooth = it) }
            amount("肤色", fx.tone) { fx.copy(tone = it) }
            amount("面部补光", fx.lighting) { fx.copy(lighting = it) }
            amount("眼部细节", fx.eyes) { fx.copy(eyes = it) }
            amount("柔光", fx.glow) { fx.copy(glow = it) }
        }
    }
    amount("补光", fx.light) { fx.copy(light = it) }
    Text("背景", style = MaterialTheme.typography.labelLarge)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        CameraScene.entries.forEach { scene ->
            FilterChip(fx.scene == scene, { change(fx.copy(scene = scene)) }, { Text(scene.name) })
        }
    }
    if (fx.scene == CameraScene.Replace) {
        OutlinedButton(onClick = { pick.launch(arrayOf("image/*", "video/*")) }) {
            Text(if (fx.media == null) "选择图片或视频" else "更换背景")
        }
        if (fx.media == null) Text("Using blur until you choose a background.")
    }
    Text("Camera effects are included in Split and Selfie recordings.", style = MaterialTheme.typography.bodySmall)
    TextButton(onClick = { change(CameraSettings()) }) { Text("重置相机效果") }
}
