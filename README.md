# AETHER-OS

Zero-cost, on-device-first Android OS controller. Separate from Relay.

## Status (2026-12-30)

Sprint 1 tree built in parallel modules. **Not yet compile-verified**: local
Gradle cannot run in the build VM (JVM TCP intercept + Android toolchain
deleted), so GitHub Actions is the compile gate.

Root Gradle config, CI workflow and `core-common` (action contract,
protected zones, audit logger, halal policy, Keystore crypto) have landed.
CI fix-loop runs until the APK builds green.

## What works now (code-complete, pending CI/device verification)

- **core-reflex** — AccessibilityService, snapshot canonicalization (clocks/
  ads/volatile masked), 64-bit Zobrist hash, pre-action gate (protected
  zones default-deny, stale snapshot, confidence, bounds), post-action
  postcondition verifier, Bezier gesture engine, 3-layer kill-switch
  (panic overlay + notification stop + volume-down), sanitized audit events.
- **core-graph** — Room UI graph (screens/edges, package+versionCode,
  success/failure counts), Dijkstra with mistake-memory edge blocking
  (weight -100 after repeated failures), cosine similarity.
- **app** — Compose dashboard, 5 tabs (Home, Control, Voice, Sense, AI; related screens behind segmented switches), dark theme, one accent, HUD overlay
  (status pill + target ring, dirty-rect redraw), floating panic button,
  notification stop, on-demand MediaProjection single-frame QC, manual-only
  WebView, persistent audit log.
- **core-voice** — real SpeechRecognizer ASR (ur-PK), keyword intent
  prefetch (English + Roman Urdu), 2-stage voice gate state machine,
  mic audio bus, MediaExtractor audio demux info.
- **core-vision-qc** — real image metrics from a picked image (Laplacian
  sharpness, brightness, contrast, colorfulness, heuristic score 0-100),
  luminance histogram. Not a VLM.
- **core-lab** — live sensor readings, capability probe with honest
  max-rate reporting, FFT peak, ultrasonic chirp generator (device support
  must be loopback-verified; no ranging claim), physics guardrail.
- **core-swarm** — OpenAI-compatible API clients (OpenRouter, Groq, Gemini,
  DeepSeek, Qwen), keys encrypted with AndroidKeyStore AES-GCM, rate-limit
  queue with backoff, tournament scorer heuristic, dream-mode queue.
- **core-jni-llm** — C++20 JNI (native hash/Zobrist mix/Bezier, verified
  against Kotlin fallback on host), model pool manager enforcing one heavy
  model resident + 600MB small-model budget, strict JSON action parser,
  GBNF grammar constant.

## Interface-only (honest status in UI, never fake)

- ECAPA speaker verification — "Model not installed", fail-closed.
- MiniLM ONNX embeddings — provider interface, returns null.
- llama.cpp / VLM inference — no bundled models; pool manager + parser ready.
- AudioPlaybackCapture bus — interface; demux -> filtered mic fallback.
- Dream mode scheduling — in-memory queue; WorkManager later.

## Halal policy

Locked in core-common (contract in progress.md): male-only voice, no music
generation/use, no living-being image generation.

## Build

GitHub Actions (ubuntu, JDK 17, Gradle 8.9, NDK 26.1.10909125): unit tests +
assembleDebug, APK artifact + release asset. compileSdk/targetSdk 35,
minSdk 29. AGP 8.5.2, Kotlin 2.0.20, Compose BOM 2024.09.00, Room 2.6.1/KSP.
