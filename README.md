# AI Companion

An Android AI companion for the Samsung Galaxy S26 (Android 16): a cute animated android girl who
chats with you, sees photos you share, talks out loud, and learns about you over time. Powered by
Claude (Anthropic API).

## Features

- **Claude-powered chat**: Claude Opus 5.5 by default (Sonnet 5.5 / Haiku 5.5 selectable).
- **Animated avatar** with expressions and lip-sync. Three interchangeable renderers:
  - the built-in android girl (works offline, no setup),
  - any **Live2D** Cubism 3+ model (import the model folder as a `.zip`),
  - any **VRM** 0.x / 1.0 3D model (import the `.vrm`, e.g. from VRoid Studio).
- **Learns from you**: after every few messages a small model extracts facts, preferences, plans,
  people and observed patterns into an on-phone memory database. Relevant memories are recalled
  automatically. You can view, add and delete memories in the app.
- **Sees**: take or pick a photo and she reacts to it.
- **Voice**: speech-to-text input and text-to-speech replies (phone engines, no token cost).
- **Usage meter**: today / this week tokens and estimated cost, 7-day chart, breakdown by job and
  model, cache hit rate, optional daily/weekly token or dollar limits (warn or block).
- **In-app updates**: Settings > App updates shows the installed version, commit and who pushed it,
  checks GitHub Releases, and installs newer builds.

## Token saving

- Prompt caching: the persona and earlier turns are replayed unchanged, so they bill at ~10%.
- Memories are picked on the phone (no API call) and never repeated while still in view.
- Photos are downscaled (768 px default) and sent only once.
- Long chats are folded into a short running summary by the small model.
- Learning is batched (every 6 messages by default) on Claude Haiku 5.5.
- Low effort and short replies by default; all of this is adjustable in Settings > Token saving.

## Install on your phone

1. Open the latest release at https://github.com/RareTango/AI-Companion/releases and download the APK
   on the phone (or use the in-app updater once installed).
2. Allow "Install unknown apps" for your browser when Android asks.
3. Open the app > Settings, paste your Anthropic API key (console.anthropic.com > API keys).

## Builds and releases

`.github/workflows/android.yml` builds a release APK on every push. Pushes to `main` (or a manual
run with "publish") create a GitHub Release `v1.0.<build>` whose notes record who pushed it and the
commit. The app's updater reads those releases.

**Signing:** add a repository secret `SIGNING_KEYSTORE_B64` (Settings > Secrets and variables >
Actions) holding a base64 PKCS12 keystore with alias `companion` and password `aicompanion`, or set
`SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD` env overrides in the workflow.
Every build must use the same key, or Android refuses to install it as an update.

## Project layout

- `app/src/main/java/.../core`: pure-Kotlin engine (Claude calls, memory, usage meter).
- `app/src/main/java/.../data`: SQLite store and settings (API key encrypted with the Android Keystore).
- `app/src/main/java/.../ui`: Jetpack Compose screens.
- `app/src/main/assets/avatar`: the avatar page (built-in SVG girl + Live2D/VRM drivers).
- `avatar-web/`: sources for the bundled Live2D / VRM renderer scripts (`npm install && npm run build`).

Live2D models and the Cubism runtime are Live2D Inc. products under their own licenses; VRM models
carry their own license terms. Only import models you're allowed to use.
