# AI Companion

An AI companion for Android (built for the Samsung Galaxy S26, Android 16) and for your PC: a cute
animated android girl who chats with you, sees photos you share, talks out loud, learns about you
over time and has moods and a personality of her own. She can run on Claude (Anthropic API) or
**completely offline** on the phone or the PC, and the phone and PC share one memory and personality.

## Features

- **Choose her brain** (Settings > Brain). Her memories, feelings and personality stay the same
  whichever you pick:
  - **Claude** (online): Claude Opus 5.5 by default (Sonnet 5.5 / Haiku 5.5 selectable).
  - **On this phone** (offline): runs a GGUF model on the phone with llama.cpp. Download a starter
    model in the app (Qwen3 1.7B/4B, Llama 3.2 3B, Gemma 3 4B), paste any GGUF link, import a file,
    or download her fine-tuned brain from your PC. Nothing leaves the phone and there's no cost.
  - **My PC**: the phone borrows the PC client's brain over your home Wi-Fi.
- **Learns from you**: every few messages she saves facts, preferences, plans, people and patterns
  she notices, plus thoughts of her own, and recalls the relevant ones automatically. You can view,
  add and delete memories.
- **Feelings**: a simulated emotional state (happiness, energy, affection, trust, missing you) that
  reacts to your conversations, settles over hours, follows the time of day, and grows slowly over
  weeks. It shows in her face and colours how she talks. These are simulated feelings, not real ones.
- **Personality**: relationship (friend, best friend, girlfriend, partner or your own words), eight
  trait sliders, how she talks, her background, likes and dislikes. If you allow it, her traits drift
  a little based on how your conversations go.
- **Animated avatar** with expressions and lip-sync: the built-in android girl, any **Live2D**
  Cubism 3+ model (`.zip`), or any **VRM** 0.x / 1.0 3D model (`.vrm`, e.g. from VRoid Studio).
- **Sees**: share a photo and she reacts to it (Claude, or a vision model such as gemma3 on the PC).
- **Voice**: speech-to-text input and spoken replies, either with the device's built-in voices or
  in **her own custom voice**, cloned on your PC from a 10-20 second recording (see below).
- **Usage meter** for Claude: tokens and cost per day/week, limits, breakdown by model.
- **Backup**: one file with memories, feelings, personality, the story so far, chats and usage. The
  phone and PC use the same format.
- **In-app updates** from GitHub Releases.

## The PC client

Every release has the PC client in three forms:

- **Windows installer**: `Aiko-Setup-<version>.exe`. It installs Aiko with Start menu and desktop
  shortcuts and doesn't need admin rights. Newer versions replace older ones and keep her data.
- **Windows portable**: `Aiko-Windows-portable-<version>.zip`. Unzip it anywhere and double-click
  `Aiko.exe`.
- **Mac / Linux**: `AI-Companion-PC-<version>.jar`. Needs Java 17 or newer:
  `java -jar AI-Companion-PC-<version>.jar`.

The Windows versions include their own Java, so nothing else needs installing. Aiko opens in your
browser at http://localhost:8765/ and puts an icon in the taskbar's notification area: click it to
open her again, or right-click it and choose Quit. Starting her again while she's running just opens
the browser. Windows may show a SmartScreen warning the first time because the app isn't code-signed:
choose "More info" > "Run anyway".

- **Chat** with the same avatar, voice and photos as on the phone.
- **Offline brain**: point it at any OpenAI-compatible server on your PC: Ollama
  (http://localhost:11434/v1, then e.g. `ollama pull qwen3:8b`), llama.cpp's llama-server or
  LM Studio. Or use Claude with your API key.
- **Phone link** (phone: Settings > PC link, enter the address and pairing code the PC shows):
  - **Sync**: both end up with the same memories, her thoughts and feelings, personality, names, the
    story so far and your chats. The newest change wins, deletions are kept, nothing is duplicated.
    With auto-sync on, the phone syncs after she learns something.
  - **Borrow the PC's brain** while you're at home.
  - **Get her trained brain** and **copy avatars** from the PC.

  The link is plain HTTP protected by the pairing code: use it on your home network only.
- **Her own voice** (Settings > Voice > Her own voice): record 10-20 seconds of speech in the
  browser, or upload a recording, and she speaks in that voice. Her mood shapes how expressive she
  sounds. It uses Chatterbox (MIT license), which runs on your PC after a one-time ~6 GB install:
  fast with an NVIDIA graphics card, a few seconds per sentence on the CPU. The phone uses this
  voice too whenever it can reach the PC, and its own voice otherwise. Only clone a voice you have
  the right to use (your own, or someone who agreed). The model adds an inaudible watermark marking
  the audio as AI-made.
- **Training** (fine-tuning): turns everything she is into a new model. Your real chats teach her
  voice, each memory becomes practice questions, and her thoughts, traits and relationship teach
  her identity. Click "Install training tools" once, pick a base model and start. The result is a
  GGUF file that's added to Ollama and can be downloaded by the phone to run offline. It needs an
  NVIDIA graphics card with ~8 GB of memory for 4B models (it falls back to the CPU, slowly, for
  small models) and Python 3.10-3.12. See `trainer/README.md`.

Its data lives in `%APPDATA%\AI-Companion` (Windows), `~/Library/Application Support/AI-Companion`
(macOS) or `~/.local/share/ai-companion` (Linux). Options: `--port`, `--data <folder>`, `--no-browser`, `--no-tray`.

## Token saving (Claude)

- Prompt caching: the persona and earlier turns are replayed unchanged, so they bill at ~10%. Her
  mood and memories go in a small per-message block so the cache keeps working.
- Memories are picked locally (no API call) and never repeated while still in view.
- Photos are downscaled (768 px default) and sent only once.
- Long chats are folded into a short running summary by the small model.
- Learning is batched (every 6 messages by default) on Claude Haiku 5.5.
- Low effort and short replies by default; all of this is adjustable in Settings.

## Install on your phone

1. Open the latest release at https://github.com/RareTango/AI-Companion/releases and download the APK
   on the phone (or use the in-app updater once installed).
2. Allow "Install unknown apps" for your browser when Android asks.
3. Open the app > Settings > Brain: download an offline model, or paste your Anthropic API key
   (console.anthropic.com > API keys).

## Builds and releases

`.github/workflows/android.yml` runs the core tests and builds the release APK and the PC jar on
every push. Pushes to `main` (or a manual run with "publish") create a GitHub Release `v1.0.<build>`
whose notes record who pushed it and the commit. The app's updater reads those releases.

**Signing:** add a repository secret `SIGNING_KEYSTORE_B64` (Settings > Secrets and variables >
Actions) holding a base64 PKCS12 keystore with alias `companion` and password `aicompanion`, or set
`SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD` env overrides in the workflow.
Every build must use the same key, or Android refuses to install it as an update.

**Building locally:** `./gradlew :core:test :desktop:fatJar` builds the PC client
(`desktop/build/dist/ai-companion-pc.jar`). The Android app also needs the Android SDK and NDK
(llama.cpp is fetched and compiled by CMake). Set `SKIP_ANDROID=1` to build only the core and PC
modules on a machine without the Android SDK.

## Project layout

- `core/`: the shared pure-Kotlin engine used by both apps: chat, memory and learning, feelings,
  personality, the brain backends (Claude, OpenAI-compatible local servers, the PC link), sync and
  backup, training data, usage meter.
- `app/`: the Android app. `src/main/cpp` is the JNI bridge to llama.cpp; `.../llm` manages
  on-phone models; `.../data` is the SQLite store and settings (secrets encrypted with the Android
  Keystore); `.../ui` the Compose screens; `src/main/assets/avatar` the avatar page.
- `desktop/`: the PC client: a small local web server (`Server.kt`), SQLite store, training runner,
  and the browser UI in `src/main/resources/web` (it reuses the phone's avatar page).
- `trainer/`: the fine-tuning script the PC client runs (`train.py`).
- `voice/`: the voice-cloning server the PC client runs (`voice_server.py`).
- `avatar-web/`: sources for the bundled Live2D / VRM renderer scripts (`npm install && npm run build`).

Live2D models and the Cubism runtime are Live2D Inc. products under their own licenses; VRM models
carry their own license terms. Only import models you're allowed to use. Model files you download
(Qwen, Llama, Gemma) come with their own licenses too.
