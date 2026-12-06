package com.raretango.aicompanion

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.speech.RecognizerIntent
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import com.raretango.aicompanion.ui.ChatScreen
import com.raretango.aicompanion.ui.CompanionTheme
import com.raretango.aicompanion.ui.MemoryScreen
import com.raretango.aicompanion.ui.PersonalityScreen
import com.raretango.aicompanion.ui.SettingsScreen
import com.raretango.aicompanion.ui.UsageScreen
import java.io.File

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            CompanionTheme {
                var attached by remember { mutableStateOf<Uri?>(null) }
                var dictated by remember { mutableStateOf<String?>(null) }
                var cameraUri by remember { mutableStateOf<Uri?>(null) }

                val speech = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
                    dictated = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
                }
                val camera = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
                    if (ok) attached = cameraUri
                }
                val gallery = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
                    if (uri != null) attached = uri
                }
                val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                    if (uri != null) vm.importAvatar(uri)
                }

                val modelPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                    if (uri != null) vm.importModel(uri)
                }

                val backupSaver = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
                    if (uri != null) vm.exportBackup(uri)
                }
                val backupOpener = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                    if (uri != null) vm.importBackup(uri)
                }

                BackHandler(enabled = vm.screen != Screen.CHAT) { vm.screen = if (vm.screen == Screen.PERSONALITY) Screen.SETTINGS else Screen.CHAT }

                when (vm.screen) {
                    Screen.CHAT -> ChatScreen(
                        vm = vm,
                        onMic = {
                            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                                .putExtra(RecognizerIntent.EXTRA_PROMPT, "Talk to ${vm.settings.companionName}")
                            try {
                                vm.stopSpeaking()
                                speech.launch(intent)
                            } catch (e: Exception) {
                                Toast.makeText(this, "Speech recognition isn't available on this phone.", Toast.LENGTH_LONG).show()
                            }
                        },
                        onCamera = {
                            val dir = File(cacheDir, "camera").apply { mkdirs() }
                            val file = File(dir, "capture_${System.currentTimeMillis()}.jpg")
                            val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
                            cameraUri = uri
                            try { camera.launch(uri) } catch (e: Exception) {
                                Toast.makeText(this, "No camera app found.", Toast.LENGTH_LONG).show()
                            }
                        },
                        onGallery = { gallery.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                        attached = attached,
                        onClearAttachment = { attached = null },
                        dictated = dictated,
                        onDictationUsed = { dictated = null },
                    )
                    Screen.SETTINGS -> SettingsScreen(
                        vm,
                        onImportAvatar = { importer.launch(arrayOf("*/*")) },
                        onImportModel = { modelPicker.launch(arrayOf("*/*")) },
                    )
                    Screen.PERSONALITY -> PersonalityScreen(vm)
                    Screen.USAGE -> UsageScreen(vm)
                    Screen.MEMORIES -> MemoryScreen(
                        vm,
                        onExport = { backupSaver.launch(vm.backupFileName()) },
                        onImport = { backupOpener.launch(arrayOf("application/json", "text/plain", "application/octet-stream")) },
                    )
                }
            }
        }
    }
}
