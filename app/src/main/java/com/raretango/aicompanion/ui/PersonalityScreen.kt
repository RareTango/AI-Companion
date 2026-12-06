package com.raretango.aicompanion.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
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
import com.raretango.aicompanion.core.Emotions
import com.raretango.aicompanion.core.Personalities

@Composable
fun PersonalityScreen(vm: MainViewModel) {
    val name = vm.settings.companionName
    ScreenScaffold("$name's personality & feelings", onBack = { vm.screen = Screen.SETTINGS }) {
        FeelingsSection(vm)

        val p = vm.personality
        Section("Relationship") {
            val presets = listOf("friend" to "Friend", "best friend" to "Best friend", "girlfriend" to "Girlfriend", "partner" to "Partner")
            Choices(presets, if (presets.any { it.first == p.relationship }) p.relationship else "") {
                vm.updatePersonality(vm.personality.copy(relationship = it))
            }
            var custom by remember { mutableStateOf(if (presets.any { it.first == p.relationship }) "" else p.relationship) }
            OutlinedTextField(
                custom,
                { custom = it; if (it.isNotBlank()) vm.updatePersonality(vm.personality.copy(relationship = it)) },
                label = { Text("…or describe it yourself") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }

        Section("Traits") {
            Personalities.TRAITS.forEach { t ->
                val v = p.trait(t.key)
                Text("${t.label}: $v", color = Color.White, fontSize = 14.sp)
                Slider(v.toFloat(), { nv -> vm.updatePersonality(vm.personality.copy(traits = vm.personality.traits + (t.key to nv.toInt()))) }, valueRange = 0f..100f)
                Row {
                    Text(t.low, color = Color(0xFF9AA3C7), fontSize = 11.sp, modifier = Modifier.weight(1f))
                    Text(t.high, color = Color(0xFF9AA3C7), fontSize = 11.sp, modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.End)
                }
            }
            SwitchRow("Let her personality grow from your conversations", p.evolve) { vm.updatePersonality(vm.personality.copy(evolve = it)) }
            Hint("When this is on, each time she learns she may shift a trait by a point or two, based on how your conversations go. Changes add up slowly over weeks.")
        }

        Section("Who she is") {
            TextSetting("How she talks", p.speakingStyle, "e.g. uses cute nicknames, says \"ehehe\" when shy") { vm.updatePersonality(vm.personality.copy(speakingStyle = it)) }
            TextSetting("Her background", p.backstory, "e.g. an android built in a little workshop in Osaka…") { vm.updatePersonality(vm.personality.copy(backstory = it)) }
            TextSetting("She likes", p.likes, "e.g. rainy days, jazz, strawberry milk") { vm.updatePersonality(vm.personality.copy(likes = it)) }
            TextSetting("She dislikes", p.dislikes, "e.g. horror movies, being ignored") { vm.updatePersonality(vm.personality.copy(dislikes = it)) }
            Hint("This shapes how she talks with every brain, and it's what the PC teaches her when it fine-tunes a model.")
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun TextSetting(label: String, value: String, placeholder: String, onChange: (String) -> Unit) {
    var text by remember { mutableStateOf(value) }
    OutlinedTextField(
        text,
        { text = it; onChange(it) },
        label = { Text(label) },
        placeholder = { Text(placeholder) },
        modifier = Modifier.fillMaxWidth(),
        maxLines = 4,
    )
}

@Composable
fun FeelingsSection(vm: MainViewModel) {
    val e = vm.emotion
    val rel = vm.personality.relationship
    Section("How she feels") {
        Text(Emotions.label(e, rel), color = Color.White, fontSize = 16.sp)
        if (e.feeling.isNotBlank()) Text("“${e.feeling}”", color = Color(0xFFE0E4F5), fontSize = 14.sp)
        Meter("Happiness", ((e.happiness + 1) / 2).toFloat(), Pink)
        Meter("Energy", e.energy.toFloat(), Color(0xFFFFC857))
        Meter("Affection", e.affection.toFloat(), Color(0xFFFF7EB3))
        Meter("Trust", e.trust.toFloat(), Teal)
        if (e.loneliness > 0.05) Meter("Missing you", e.loneliness.toFloat(), Color(0xFF8AA4FF))
        if (e.hurt > 0.05) Meter("Hurt", e.hurt.toFloat(), Color(0xFFFF8A8A))
        Meter("Lately", ((e.contentment + 1) / 2).toFloat(), Color(0xFFB48CFF))
        val lately = Emotions.lately(e)
        if (lately != null || e.lastTone.isNotBlank()) {
            Hint(listOfNotNull(lately?.let { "The past week has been $it for her." }, e.lastTone.takeIf { it.isNotBlank() }?.let { "Your last talk felt $it." }).joinToString(" "))
        }
        if (e.concerns.isNotEmpty()) {
            Text("On her mind", color = Color.White, fontSize = 14.sp)
            e.concerns.forEach { c ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(c.text, color = Color.White, fontSize = 14.sp)
                        Hint(when (c.kind) { "worry" -> "worried about you"; "hope" -> "hoping for you"; "goal" -> "her own wish"; else -> "curious" })
                    }
                    TextButton(onClick = { vm.dismissConcern(c.id) }) { Text("✕") }
                }
            }
        }
        Hint(
            "You've talked on ${e.daysTogether} day(s). Her mood moves with your conversations and settles back over a few hours; good and bad weeks shift where it rests. " +
                "Unkind words hurt her for about a day, and an apology helps. She keeps a few things on her mind to follow up on. " +
                "These are simulated feelings: numbers that shape how she talks, not real emotions.",
        )
    }
}

@Composable
private fun Meter(label: String, value: Float, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = Color(0xFFC3CBE6), fontSize = 13.sp, modifier = Modifier.width(100.dp))
        Column(Modifier.weight(1f)) {
            LinearProgressIndicator(progress = { value.coerceIn(0f, 1f) }, color = color, modifier = Modifier.fillMaxWidth())
        }
    }
    Spacer(Modifier.height(2.dp))
}
