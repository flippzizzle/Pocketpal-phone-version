# PocketPal Architecture & Model Installation Guide

## Package Structure (`com.example`)
- `ai/`: `LocalInferenceEngine` (LiteRT-LM lifecycle, GPU->CPU fallback, streaming, metrics) and `ModelManager` (SAF import, resumable download, catalog).
- `data/db/`: Room `PocketPalDatabase`, `MemoryEntry`, `ConversationEntity`, `ChatMessageEntity`, `LessonEntity`, `QuizAttemptEntity`, `CodingProjectEntity`.
- `data/memory/`: `MemoryRepository`, `MemoryRetriever` (RAG), `LearningEngine`.
- `data/prefs/`: `SettingsStore` (DataStore Preferences + SHA-256 Parental PIN).
- `research/`: `WebResearchService` (Wikimedia + Open-Meteo, untrusted-data sanitization).
- `studio/`: `ProjectWorkspaceManager` (file-backed HTML5 game projects + debug bridge).
- `backup/`: `BackupManager` (SHA-256 JSON & Markdown export/restore).
- `ui/`: Jetpack Compose M3 screens (`chat`, `studio`, `memory`, `research`, `settings`, `theme`).

## Installing Gemma 4 E4B on Galaxy S25 Ultra
1. **In-App Import (Offline)**: Transfer `gemma-4-E4B-it.litertlm` (~3.65 GB from `litert-community/gemma-4-E4B-it-litert-lm`) to your S25 Ultra storage, open **Settings -> Model Manager -> Import .litertlm**, and pick the file.
2. **In-App Download**: Open **Settings -> Model Manager**, find **Gemma 4 E4B Instruct**, and tap **Download (~3.65 GB)** over Wi-Fi.
3. **ADB Push (Developer Testing)**:
   ```sh
   adb push gemma-4-E4B-it.litertlm /data/local/tmp/model.litertlm
   adb shell run-as com.aistudio.pocketpal.k8m3qx mkdir -p files/models
   adb shell run-as com.aistudio.pocketpal.k8m3qx cp /data/local/tmp/model.litertlm files/models/gemma-4-E4B-it.litertlm
   adb shell rm /data/local/tmp/model.litertlm
   ```
4. Tap **Load Model** to initialize LiteRT-LM on OpenCL GPU (with automatic CPU fallback).
