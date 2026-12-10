# PocketPal — Preserved Master Development Specification & Roadmap

Original PDF preserved at: `/public/assets/aistudio/PocketPal_Android___Master_Development_Specification_59a61732.PDF`

## Target Adaptation
- **Adapted Hardware Profile**: Samsung Galaxy S25 Ultra (12 GB physical RAM, ARM64), maintaining adaptive portrait/landscape and tablet (`NavigationRail`) compatibility.
- **Primary Model**: Gemma 4 E4B (`litert-community/gemma-4-E4B-it-litert-lm` -> `gemma-4-E4B-it.litertlm`, ~3.65 GB) via Google's `com.google.ai.edge.litertlm:litertlm-android` runtime, with `Gemma 4 E2B` and `Qwen3 0.6B` also supported.

## Core Architecture & Features Implemented (v0.1.0)
1. **Genuine Offline Inference (`LocalInferenceEngine` & `ModelManager`)**
   - Single-thread background executor + `Mutex` owning LiteRT-LM `Engine` and `Conversation`.
   - GPU (`OpenCL`) acceleration with automatic CPU fallback if GPU initialization fails.
   - Streaming generation, cancellation (`cancelProcess()`), sampler tuning (`temperature`, `topK`, `topP`), real TTFT & tokens/sec measurements, and live RAM/storage diagnostics.
   - SAF `.litertlm` model import and verified Hugging Face resumable download, stored outside APK in `filesDir/models/`.
2. **Permanent Memory Bank, RAG & Automatic Learning (`PocketPalDatabase`, `MemoryRetriever`, `LearningEngine`)**
   - Room SQLite persistence independent of loaded model across restarts and model swaps.
   - Metadata: title, content, category, tags, source classification (`User-supplied`, `Fictional`, `Verified external`, `Unverified AI`), verification status, citation URL, importance, retrieval count, revision history, pinning, and `supersededById`.
   - Budgeted keyword/entity/correction/recency RAG retriever with clickable memory inspection chips in Chat.
   - Explicit & automatic learning with contradiction/duplicate detection, credential/secret filtering, and superseding revisions.
3. **Coding Assistance, Project File Management, HTML5 Game Development, Live Preview & Debugging (`StudioScreen`, `ProjectWorkspaceManager`)**
   - Multi-project workspace in `filesDir/projects/` with playable HTML5 Canvas templates (`Star Runner`, `Hop Bot`, `Neon Grid`, `Blank Canvas`).
   - File CRUD, JetBrains Mono code editor with quick coding symbol bar, and standalone HTML export via SAF.
   - Sandboxed WebView live preview with injected `PocketPalDebug` bridge + `WebChromeClient.onConsoleMessage` + `WebViewClient.onReceivedError` live debug console.
   - Offline AI Coding Assistant ("AI Fix Errors", "Explain File", custom coding prompts) with one-tap "Apply to File" and Undo.
4. **Training Lab & Learning Dashboard (`MemoryScreen`)**
   - Structured lessons indexed into Permanent Memory, objective quiz evaluation against expected keywords, and real measured totals explaining RAG vs neural network retraining.
5. **Optional Internet Research (`WebResearchService`, `ResearchScreen`)**
   - Modular free providers: Wikimedia / Wikipedia REST & Search APIs + Open-Meteo weather API.
   - Gated by `Offline Only` (default), `Ask First`, and `Automatic`, protected by optional Parental PIN, with clickable citations and "Save to Memory".
6. **Backup, Restore & Data Portability (`BackupManager`)**
   - Full JSON export/restore with SHA-256 integrity verification and duplicate skipping, plus readable Markdown export via SAF.

## Preserved Future Roadmap (For Upcoming Incremental Sessions)
- **Phase 4 Expansion**: Full-screen customizable animated companion face (custom eye/mouth shapes, accessories, color picker), Android Text-to-Speech (`TextToSpeech`) and explicit-interaction Speech-to-Text (`SpeechRecognizer`), separate volume/haptics settings.
- **Phase 5 Expansion**: Rule-based Game Room (Tic-Tac-Toe, Connect Four, Checkers, Chess, Hangman) with optional local LLM commentary.
