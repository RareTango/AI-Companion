package com.raretango.aicompanion.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.raretango.aicompanion.BuildConfig
import com.raretango.aicompanion.MainViewModel
import com.raretango.aicompanion.Screen
import com.raretango.aicompanion.core.Models
import java.util.Locale

@Composable
fun ScreenScaffold(title: String, onBack: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().background(BackgroundBrush).statusBarsPadding().navigationBarsPadding()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(4.dp)) {
            IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, "Back", tint = Color.White) }
            Text(title, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
        }
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 14.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content,
        )
    }
}

@Composable
fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(shape = RoundedCornerShape(18.dp), color = Color(0xCC1E2440), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, color = Teal, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            content()
        }
    }
}

@Composable
fun Hint(text: String) = Text(text, color = Color(0xFF9AA3C7), fontSize = 12.sp)

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun Choices(options: List<Pair<String, String>>, selected: String, onSelect: (String) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEach { (value, label) ->
            FilterChip(selected = value == selected, onClick = { onSelect(value) }, label = { Text(label) })
        }
    }
}

@Composable
fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = Color.White, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
fun NumberField(label: String, value: String, onValue: (String) -> Unit, modifier: Modifier = Modifier) {
    var text by remember { mutableStateOf(value) }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it.filter { c -> c.isDigit() || c == '.' }; onValue(text) },
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = modifier,
    )
}

@Composable
fun SettingsScreen(vm: MainViewModel, onImportAvatar: () -> Unit) {
    val s = vm.settings
    val a = vm.appPrefs
    var confirmDelete by remember { mutableStateOf(false) }

    ScreenScaffold("Settings", onBack = { vm.screen = Screen.CHAT }) {
        Section("Claude") {
            var key by remember { mutableStateOf(s.apiKey) }
            OutlinedTextField(
                value = key,
                onValueChange = { key = it.trim(); vm.updateSettings(vm.settings.copy(apiKey = key)) },
                label = { Text("Anthropic API key") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )
            Hint("Create one at console.anthropic.com > API keys. It's stored encrypted on this phone and only sent to Anthropic.")
            Text("Chat model", color = Color.White)
            Choices(Models.SELECTABLE.map { it.id to it.label }, s.chatModel) { vm.updateSettings(vm.settings.copy(chatModel = it)) }
            Text("Memory & summary model (background jobs)", color = Color.White)
            Choices(Models.SELECTABLE.map { it.id to it.label }, s.memoryModel) { vm.updateSettings(vm.settings.copy(memoryModel = it)) }
            Text("Thinking effort", color = Color.White)
            Choices(listOf("low" to "Low (cheapest)", "medium" to "Medium", "high" to "High"), s.effort) { vm.updateSettings(vm.settings.copy(effort = it)) }
            Text("Reply length", color = Color.White)
            Choices(listOf("short" to "Short", "medium" to "Medium", "long" to "Long"), s.replyLength) { vm.updateSettings(vm.settings.copy(replyLength = it)) }
            SwitchRow("Automatic fallback if a reply is refused", s.useFallback) { vm.updateSettings(vm.settings.copy(useFallback = it)) }
        }

        Section("Companion") {
            var name by remember { mutableStateOf(s.companionName) }
            OutlinedTextField(name, { name = it; vm.updateSettings(vm.settings.copy(companionName = it.ifBlank { "Aiko" })) }, label = { Text("Her name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            var user by remember { mutableStateOf(s.userName) }
            OutlinedTextField(user, { user = it; vm.updateSettings(vm.settings.copy(userName = it)) }, label = { Text("Your name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            SwitchRow("Read replies aloud", a.voiceEnabled) { vm.updateAppPrefs(vm.appPrefs.copy(voiceEnabled = it)) }
            Text("Voice speed ${String.format(Locale.US, "%.1f", a.speechRate)}x", color = Color.White)
            Slider(a.speechRate, { vm.updateAppPrefs(vm.appPrefs.copy(speechRate = it)) }, valueRange = 0.6f..1.6f)
            Text("Voice pitch ${String.format(Locale.US, "%.2f", a.speechPitch)}", color = Color.White)
            Slider(a.speechPitch, { vm.updateAppPrefs(vm.appPrefs.copy(speechPitch = it)) }, valueRange = 0.7f..1.8f)
            Hint("Voice uses your phone's text-to-speech (Samsung or Google), so it costs no tokens. Change the voice in Android Settings > Text-to-speech.")
        }

        Section("Avatar") {
            AvatarRow("Built-in android girl", selected = a.avatarType == "builtin", onSelect = { vm.selectAvatar("builtin", "") }, onDelete = null)
            vm.installedAvatars.forEach { av ->
                AvatarRow(
                    "${av.name} (${if (av.type == "vrm") "3D VRM" else "Live2D"})",
                    selected = a.avatarPath == av.path,
                    onSelect = { vm.selectAvatar(av.type, av.path) },
                    onDelete = { vm.deleteAvatar(av) },
                )
            }
            Button(onClick = onImportAvatar) { Text("Import Live2D (.zip) or VRM (.vrm)") }
            Hint("Live2D: zip the whole model folder (with the .model3.json, .moc3, textures and motions). Its runtime loads from Live2D's site the first time, or import live2dcubismcore.min.js here to use it offline. VRM: pick the .vrm file, e.g. one made in VRoid Studio.")
        }

        Section("Token saving") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NumberField("Max reply tokens", s.maxReplyTokens.toString(), { it.toLongOrNull()?.let { v -> vm.updateSettings(vm.settings.copy(maxReplyTokens = v.coerceIn(256, 16000))) } }, Modifier.weight(1f))
                NumberField("Memories per message", s.memoriesPerMessage.toString(), { it.toIntOrNull()?.let { v -> vm.updateSettings(vm.settings.copy(memoriesPerMessage = v.coerceIn(0, 20))) } }, Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NumberField("Summarise after (msgs)", s.historyLimit.toString(), { it.toIntOrNull()?.let { v -> vm.updateSettings(vm.settings.copy(historyLimit = v.coerceIn(8, 200))) } }, Modifier.weight(1f))
                NumberField("Keep word-for-word", s.keepRecent.toString(), { it.toIntOrNull()?.let { v -> vm.updateSettings(vm.settings.copy(keepRecent = v.coerceIn(2, 100))) } }, Modifier.weight(1f))
            }
            NumberField("Learn after this many of your messages", s.learnEvery.toString(), { it.toIntOrNull()?.let { v -> vm.updateSettings(vm.settings.copy(learnEvery = v.coerceIn(1, 50))) } }, Modifier.fillMaxWidth())
            Text("Photo size sent to Claude", color = Color.White)
            Choices(listOf("512" to "512 px (~350 tokens)", "768" to "768 px (~800)", "1024" to "1024 px (~1,400)"), s.imageMaxSide.toString()) {
                vm.updateSettings(vm.settings.copy(imageMaxSide = it.toInt()))
            }
            Hint("Already on: prompt caching (repeated context costs ~10%), memories chosen on the phone, photos sent only once, old messages folded into a short summary, and learning batched on the memory model.")
        }

        Section("Usage limits") {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NumberField("Daily tokens (0 = none)", s.dailyTokenLimit.toString(), { it.toLongOrNull()?.let { v -> vm.updateSettings(vm.settings.copy(dailyTokenLimit = v)) } }, Modifier.weight(1f))
                NumberField("Weekly tokens", s.weeklyTokenLimit.toString(), { it.toLongOrNull()?.let { v -> vm.updateSettings(vm.settings.copy(weeklyTokenLimit = v)) } }, Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NumberField("Daily $ (0 = none)", trimZero(s.dailyCostLimit), { it.toDoubleOrNull()?.let { v -> vm.updateSettings(vm.settings.copy(dailyCostLimit = v)) } }, Modifier.weight(1f))
                NumberField("Weekly $", trimZero(s.weeklyCostLimit), { it.toDoubleOrNull()?.let { v -> vm.updateSettings(vm.settings.copy(weeklyCostLimit = v)) } }, Modifier.weight(1f))
            }
            SwitchRow("Block sending when a limit is reached", s.hardStop) { vm.updateSettings(vm.settings.copy(hardStop = it)) }
            OutlinedButton(onClick = { vm.screen = Screen.USAGE }) { Text("Open usage meter") }
        }

        Section("Conversation") {
            OutlinedButton(onClick = { vm.startFreshConversation(); vm.screen = Screen.CHAT }) { Text("Start a fresh conversation (keeps memories)") }
            OutlinedButton(onClick = { confirmDelete = true }) { Text("Delete chat history") }
            OutlinedButton(onClick = { vm.screen = Screen.MEMORIES }) { Text("Back up or restore her memory") }
        }

        UpdatesSection(vm)
        Spacer(Modifier.height(24.dp))
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete chat history?") },
            text = { Text("All messages and photos are removed from this phone. Her memories stay unless you clear them on the Memories screen. Save a backup first if you might want them back.") },
            confirmButton = { TextButton(onClick = { confirmDelete = false; vm.deleteChatHistory() }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

private fun trimZero(v: Double) = if (v == 0.0) "0" else String.format(Locale.US, "%.2f", v)

@Composable
private fun AvatarRow(label: String, selected: Boolean, onSelect: () -> Unit, onDelete: (() -> Unit)?) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        FilterChip(selected = selected, onClick = onSelect, label = { Text(label) }, modifier = Modifier.weight(1f))
        if (onDelete != null) IconButton(onClick = onDelete) { Icon(Icons.Filled.Delete, "Delete", tint = Color(0xFFFF8A8A)) }
    }
}

@Composable
private fun UpdatesSection(vm: MainViewModel) {
    val u = vm.update
    Section("App updates") {
        InfoLine("Installed version", "${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE})")
        InfoLine("Pushed by", BuildConfig.PUSHED_BY)
        InfoLine("Commit", BuildConfig.GIT_SHA.take(7))
        InfoLine("Branch", BuildConfig.GIT_BRANCH)
        InfoLine("Built", BuildConfig.BUILD_TIME.replace('T', ' ').substringBefore('.'))
        Spacer(Modifier.height(4.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = vm::checkForUpdate, enabled = !u.checking && u.progress == null) {
                Text(if (u.checking) "Checking…" else "Check for updates")
            }
        }
        u.error?.let { Text(it, color = Color(0xFFFF8A8A), fontSize = 13.sp) }
        u.release?.let { r ->
            Surface(shape = RoundedCornerShape(12.dp), color = Color(0xFF262D52), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text("Latest on GitHub", color = Teal, fontWeight = FontWeight.SemiBold)
                    InfoLine("Version", "${r.versionName} (build ${r.versionCode})")
                    InfoLine("Pushed by", r.pushedBy)
                    if (r.commit.isNotBlank()) InfoLine("Commit", r.commit.take(7))
                    if (r.commitMessage.isNotBlank()) InfoLine("Change", r.commitMessage)
                    InfoLine("Published", r.publishedAt.replace('T', ' ').removeSuffix("Z"))
                }
            }
            if (r.apkUrl != null) {
                Button(onClick = vm::installUpdate, enabled = u.progress == null) {
                    Text(if (r.isNewer) "Update now" else "Reinstall this version")
                }
            }
        }
        u.progress?.let { LinearProgressIndicator(progress = { it }, modifier = Modifier.fillMaxWidth()) }
        u.status?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp) }
        Hint("Updates come from github.com/${BuildConfig.GITHUB_REPO}/releases. Android asks you to confirm each install.")
    }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row {
        Text(label, color = Color(0xFF9AA3C7), fontSize = 13.sp, modifier = Modifier.width(120.dp))
        Text(value, color = Color.White, fontSize = 13.sp, fontFamily = if (label == "Commit") FontFamily.Monospace else FontFamily.Default)
    }
}
