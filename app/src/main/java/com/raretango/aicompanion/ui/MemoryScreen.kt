package com.raretango.aicompanion.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.raretango.aicompanion.MainViewModel
import com.raretango.aicompanion.Screen

@Composable
fun MemoryScreen(vm: MainViewModel) {
    var newMemory by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf(false) }
    val name = vm.settings.companionName
    ScreenScaffold("What $name remembers", onBack = { vm.screen = Screen.CHAT }) {
        Section("Teach her something") {
            OutlinedTextField(
                value = newMemory,
                onValueChange = { newMemory = it },
                placeholder = { Text("e.g. My birthday is March 3rd") },
                modifier = Modifier.fillMaxWidth(),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { vm.addMemory(newMemory); newMemory = "" }, enabled = newMemory.isNotBlank()) { Text("Remember this") }
                OutlinedButton(onClick = vm::learnNow, enabled = !vm.learning) { Text(if (vm.learning) "Learning…" else "Learn from chat now") }
            }
            Hint("She also learns by herself every ${vm.settings.learnEvery} messages: facts, preferences, plans, people, and patterns she notices, such as when you usually chat. Saving a memory here costs no tokens.")
        }
        if (vm.summary.isNotBlank()) {
            Section("Story so far") { Text(vm.summary, color = Color.White, fontSize = 14.sp) }
        }
        Section("Memories (${vm.memories.size})") {
            if (vm.memories.isEmpty()) Hint("Nothing yet. Chat for a bit and she'll start remembering.")
            vm.memories.forEach { m ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(m.text, color = Color.White, fontSize = 14.sp)
                        Text("${m.category} · " + "★".repeat(m.importance) + if (m.useCount > 0) " · recalled ${m.useCount}x" else "", color = Color(0xFF9AA3C7), fontSize = 11.sp)
                    }
                    IconButton(onClick = { vm.deleteMemory(m.id) }) { Icon(Icons.Filled.Delete, "Forget", tint = Color(0xFFFF8A8A)) }
                }
            }
            if (vm.memories.isNotEmpty()) OutlinedButton(onClick = { confirm = true }) { Text("Forget everything") }
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Forget everything?") },
            text = { Text("All memories and the conversation summary are deleted from this phone. This can't be undone.") },
            confirmButton = { TextButton(onClick = { confirm = false; vm.forgetEverything() }) { Text("Forget") } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }
}
