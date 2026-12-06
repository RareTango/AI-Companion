package com.raretango.aicompanion.ui

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.raretango.aicompanion.MainViewModel
import com.raretango.aicompanion.Screen
import com.raretango.aicompanion.avatar.AvatarView
import com.raretango.aicompanion.core.Brains
import com.raretango.aicompanion.core.ChatMessage
import com.raretango.aicompanion.core.Emotions

@Composable
fun ChatScreen(
    vm: MainViewModel,
    onMic: () -> Unit,
    onCamera: () -> Unit,
    onGallery: () -> Unit,
    attached: Uri?,
    onClearAttachment: () -> Unit,
    dictated: String?,
    onDictationUsed: () -> Unit,
) {
    var input by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(dictated) {
        if (!dictated.isNullOrBlank()) {
            input = if (input.isBlank()) dictated else "$input $dictated"
            onDictationUsed()
        }
    }
    Box(Modifier.fillMaxSize().background(BackgroundBrush)) {
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
            Box(Modifier.fillMaxWidth().weight(0.9f)) {
                AvatarView(
                    controller = vm.avatar,
                    avatarType = vm.appPrefs.avatarType,
                    avatarPath = vm.appPrefs.avatarPath,
                    modelsDir = vm.avatars.root,
                    onEvent = vm::onAvatarEvent,
                    modifier = Modifier.fillMaxSize(),
                )
                TopBar(vm)
                if (vm.speaking) {
                    TextButton(onClick = vm::stopSpeaking, modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp)) {
                        Text("Stop voice")
                    }
                }
            }
            Messages(vm, Modifier.fillMaxWidth().weight(1f))
            Banner(vm)
            if (attached != null) {
                Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Photo attached", color = MaterialTheme.colorScheme.primary, fontSize = 13.sp)
                    TextButton(onClick = onClearAttachment) { Text("Remove") }
                }
            }
            InputBar(
                text = input,
                onText = { input = it },
                sending = vm.sending,
                onSend = {
                    vm.send(input.trim(), attached)
                    input = ""
                    onClearAttachment()
                },
                onMic = onMic,
                onCamera = onCamera,
                onGallery = onGallery,
                canSend = input.isNotBlank() || attached != null,
            )
        }
    }
}

@Composable
private fun TopBar(vm: MainViewModel) {
    Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
        val b = vm.budget
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = Color(0x88101530),
            modifier = Modifier.clickable { vm.screen = Screen.USAGE },
        ) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                Text(
                    if (b == null) "Usage" else "Today ${fmtTokens(b.today.totalTokens)} · ${fmtUsd(b.today.costUsd)}",
                    fontSize = 12.sp, color = Color.White,
                )
                if (b != null) {
                    Text("Week ${fmtTokens(b.week.totalTokens)} · ${fmtUsd(b.week.costUsd)}", fontSize = 11.sp, color = Color(0xFFC3CBE6))
                    val frac = maxOf(b.dailyFraction, b.weeklyFraction)
                    if (frac > 0) {
                        LinearProgressIndicator(
                            progress = { frac.toFloat().coerceIn(0f, 1f) },
                            modifier = Modifier.width(110.dp).padding(top = 3.dp),
                            color = if (frac >= 1) Color(0xFFFF6B6B) else if (frac > 0.8) Color(0xFFFFC857) else Teal,
                        )
                    }
                }
            }
        }
        Spacer(Modifier.weight(1f))
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.clickable { vm.screen = Screen.PERSONALITY }) {
            Text(vm.settings.companionName, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
            Text(Emotions.label(vm.emotion, vm.personality.relationship), color = Color(0xFFC3CBE6), fontSize = 11.sp)
        }
        Spacer(Modifier.weight(1f))
        IconButton(onClick = { vm.screen = Screen.MEMORIES }) { Icon(Icons.Filled.Favorite, "Memories", tint = Pink) }
        IconButton(onClick = { vm.screen = Screen.SETTINGS }) { Icon(Icons.Filled.Settings, "Settings", tint = Color.White) }
    }
}

@Composable
private fun Messages(vm: MainViewModel, modifier: Modifier) {
    val list = vm.messages.toList() + listOfNotNull(vm.pending)
    val state = rememberLazyListState()
    LaunchedEffect(list.size, vm.sending, vm.partialReply?.length?.div(40)) { if (list.isNotEmpty()) state.animateScrollToItem(list.size - 1) }
    val problem = vm.brainProblem()
    if (problem != null && list.isEmpty()) {
        Box(modifier.padding(24.dp), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Hi! I need a brain before we can talk.", color = Color.White)
                Text(problem, color = Color(0xFFC3CBE6), fontSize = 13.sp)
                TextButton(onClick = { vm.screen = Screen.SETTINGS }) { Text("Open Settings > Brain") }
            }
        }
        return
    }
    LazyColumn(modifier, state = state, contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(list, key = { "${it.id}-${it.ts}-${it.role}" }) { m -> Bubble(m, vm.settings.companionName) }
        if (vm.sending) {
            val partial = vm.partialReply
            if (partial.isNullOrBlank()) item { Typing(vm.settings.companionName) }
            else item { Bubble(ChatMessage(role = "assistant", displayText = partial + " ▍", apiText = "", ts = 0), vm.settings.companionName) }
            if (vm.settings.brain == Brains.LOCAL) item {
                TextButton(onClick = vm::stopReply) { Text("Stop") }
            }
        }
    }
}

@Composable
private fun Bubble(m: ChatMessage, name: String) {
    val mine = m.role == "user"
    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start) {
        Surface(
            shape = RoundedCornerShape(18.dp, 18.dp, if (mine) 4.dp else 18.dp, if (mine) 18.dp else 4.dp),
            color = if (mine) Color(0xFF2F7FD6) else Color(0xEE262D52),
            modifier = Modifier.widthIn(max = 300.dp),
        ) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 9.dp)) {
                if (!mine) Text(name, color = Teal, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                m.imagePath?.let { Thumbnail(it) }
                if (m.displayText.isNotBlank()) Text(m.displayText, color = Color.White, fontSize = 15.sp)
            }
        }
    }
}

@Composable
private fun Thumbnail(path: String) {
    val bmp = remember(path) {
        runCatching {
            val opts = BitmapFactory.Options().apply { inSampleSize = 2 }
            BitmapFactory.decodeFile(path, opts)?.asImageBitmap()
        }.getOrNull()
    }
    if (bmp != null) {
        Image(
            bmp, contentDescription = "Photo", contentScale = ContentScale.Crop,
            modifier = Modifier.padding(vertical = 4.dp).size(180.dp, 135.dp).clip(RoundedCornerShape(12.dp)),
        )
    }
}

@Composable
private fun Typing(name: String) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(4.dp)) {
        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Teal)
        Spacer(Modifier.width(8.dp))
        Text("$name is thinking…", color = Color(0xFFC3CBE6), fontSize = 13.sp)
    }
}

@Composable
private fun Banner(vm: MainViewModel) {
    val text = vm.error ?: vm.notice ?: return
    val isError = vm.error != null
    Surface(
        color = if (isError) Color(0xFF5A1E2C) else Color(0xFF1E3A4A),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text, color = Color.White, fontSize = 13.sp, modifier = Modifier.weight(1f).padding(vertical = 8.dp))
            TextButton(onClick = { vm.error = null; vm.notice = null }) { Text("OK") }
        }
    }
}

@Composable
private fun InputBar(
    text: String,
    onText: (String) -> Unit,
    sending: Boolean,
    canSend: Boolean,
    onSend: () -> Unit,
    onMic: () -> Unit,
    onCamera: () -> Unit,
    onGallery: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box {
            RoundButton("📷") { menu = true }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Take a photo") }, onClick = { menu = false; onCamera() })
                DropdownMenuItem(text = { Text("Choose from gallery") }, onClick = { menu = false; onGallery() })
            }
        }
        OutlinedTextField(
            value = text,
            onValueChange = onText,
            placeholder = { Text("Say something…") },
            modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
            maxLines = 4,
            shape = RoundedCornerShape(22.dp),
        )
        RoundButton("🎤", onClick = onMic)
        Spacer(Modifier.width(6.dp))
        IconButton(
            onClick = onSend,
            enabled = canSend && !sending,
            modifier = Modifier.size(46.dp).clip(CircleShape).background(if (canSend && !sending) Teal else Color(0xFF3A4166)),
        ) { Icon(Icons.Filled.Send, "Send", tint = Color(0xFF0B2A33)) }
    }
}

@Composable
private fun RoundButton(label: String, onClick: () -> Unit) {
    Box(
        Modifier.size(42.dp).clip(CircleShape).background(Color(0xFF2A3154)).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(label, fontSize = 18.sp) }
}
