# 🇩🇪 Übersetzen

Android app: **share a German voice message or screenshot** into it → get **English** or **العربية** (or both).

* 📲 Appears in Android's share menu (WhatsApp, Telegram, Gallery, Files…)
* 🎧 Voice messages (.opus/.ogg/.m4a/.mp3…) → German text with **Whisper** (sherpa-onnx), on the phone. Model downloads once: ⚡ Fast ~160 MB or 🎯 Accurate ~375 MB
* 📸 Screenshots → text with ML Kit text recognition, offline
* 📱 **Translate other apps**: a floating 🇩🇪 button over every app → captures the screen, reads the German and lays the translation over it (tap to close, long-press to stop)
* 🌍 Translation with ML Kit on-device translation (German → English / Arabic), model downloads once (~30 MB each)
* ✏️ Fix the German text and translate again · copy · share · recent history
* 🤫 Silent daily self-update from this repo's releases (`vN`, asset `uebersetzen.apk`); also installed and updated by JAMA

Build: GitHub Actions (`.github/workflows/build.yml`) runs the robot test (`tests/play.test.js`), fetches the sherpa-onnx AAR, builds the signed APK, publishes release `vN` (version 1.0.N).

Designed by Muhammad Toffaha
