# AETHER-OS

Zero-cost, on-device-first Android OS controller. Separate from Relay.

## Status (2026-12-30)

Sprint 1 tree built in parallel modules, then the owner's final UX cut.
**Not yet compile-verified**: local Gradle cannot run in the build VM
(JVM TCP intercept + Android toolchain deleted), so GitHub Actions is
the compile gate. CI fix-loop runs until the APK builds green.

## What the user sees (final UX cut)

Only four destinations, nothing else:

- **Permissions gate** — first start asks for everything the backend
  needs (accessibility, overlay, notifications, microphone), one Allow
  each, auto-advances when granted. If one is later turned off, only a
  one-line "X band hai" + Allow comes back.
- **Chats** — old chats list, tap to open, long-press deletes, + for a
  new chat, call icon starts a voice call in that chat.
- **Chat** — bubbles, text input, call button. Runs the phone by text.
- **Voice call** — listening indicator, live transcript, spoken replies
  (male-leaning TTS). Runs the phone by voice. No panic button: the
  user stops by voice, in any words.

No Setup, Reflex, Graph, Vision, Lab, log or activity screens. All of
that is backend only. HUD overlay (extremely small app logo in corner only, acting human-like) and the
notification STOP action stay in the backend, not as screens.

## Understanding: semantic, no fixed commands

There are no magic words or fixed phrases. The user speaks naturally —
Urdu script, Roman Urdu, English, or mixed — and meaning is followed:

1. With a swarm API key saved, the LLM classifies intent + target as
   structured JSON (stop / open app / tap / back / home / scroll /
   destructive / question) in any language.
2. Offline, a prototype-embedding classifier matches the utterance
   against many paraphrases per intent (hashed word + character n-gram
   embedding, cosine similarity, slot extraction for app/tap targets).
3. Unclear meaning gets a clarification question, never a guessed
   action. Destructive and protected actions stay gated.

API keys are added in chat (`api key groq <key>`), stored encrypted in
the Android Keystore, never echoed or saved in chat history.

## Speaker voice model (real)

3D-Speaker CAM++ (zh/en, 16 kHz) ONNX from the sherpa-onnx release,
downloaded once on first voice call (~27 MB, exact-size checked),
run with ONNX Runtime Android. Kaldi-style 80-bin log-mel fbank + CMN
features, cosine verification against the enrolled owner embedding
(first call enrolls). Fail-closed for destructive commands when the
voice is not verified; ordinary chat/commands still work with an
honest note. Model URL:
https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx
(28,281,165 bytes, verified 2026-12-30).

## Backend modules (code-complete, pending CI/device verification)

- **core-reflex** — AccessibilityService, snapshot canonicalization,
  Zobrist hash, pre-action gate (protected zones default-deny),
  postcondition verifier, Bezier gestures, kill-switch (voice stop +
  notification + volume-down), sanitized audit events.
- **core-graph** — Room UI graph, Dijkstra, mistake memory, cosine.
- **core-voice** — SpeechRecognizer ASR (ur-PK), CAM++ speaker
  verification (above), mic audio bus, demux info. Keyword intent
  prefetch remains for the internal 2-stage gate only; the user-facing
  chat/voice path is semantic.
- **core-vision-qc** — Smart Eye (below) + real image metrics/histogram.
- **core-lab** — live sensors, capability probe, FFT, chirp, physics
  guardrail.
- **core-swarm** — OpenAI-compatible clients (OpenRouter, Groq, Gemini,
  DeepSeek, Qwen), Keystore-encrypted keys, rate queue, tournament,
  dream queue.
- **core-jni-llm** — C++20 JNI, model pool budgets, strict parser, GBNF.
- **core-common** — action contract, protected zones, audit logger,
  halal policy, Keystore crypto.


## Smart Eye (layered on-device perception)

Cloud pixel-vision (Skydive-style) streams your screen to a server and
guesses coordinates. The Smart Eye never sends the screen anywhere; it
layers exact on-device sources, cheapest first:

| Layer | Technology | Status |
|---|---|---|
| L1 Semantic tree | AccessibilityService nodes (exact text/bounds/clickable) | Real |
| L2 Screenshot | AccessibilityService.takeScreenshot, API 30+ guard, honest null on protected/failure | Real |
| L3 OCR | ML Kit Text Recognition 16.0.1, bundled model, offline, forever-free | Real |
| L4 Fusion | EyeElement merge, IoU>0.5 dedupe, tree wins over OCR | Real, unit-tested |
| L5 Grounding | Spoken description -> element, hashed word/bigram/char-ngram cosine, threshold + clarification when unsure | Real, unit-tested |
| L6 Temporal delta | EyeFrame diff: appeared/disappeared/moved (post-action verify upgrade) | Real, unit-tested |
| L7 VLM | SmartEyeVlm interface; candidates SmolVLM-256M/500M, Qwen2.5-VL-3B Q4 under one-heavy-model RAM rule | Interface only, returns null honestly |

Wiring: tap-by-text tries the tree first; when the tree is blind
(canvas/image/WebView text) it falls back to screenshot + OCR + fusion
+ grounding. Protected package/text checks and the kill switch apply
on both paths; unsure grounding asks instead of guessing a tap. No new
screens, no on-screen markers. Screen analysis only: no face
recognition or identification anywhere.

## Interface-only (honest, never fake)

- MiniLM ONNX embeddings — provider interface, returns null.
- llama.cpp inference — no bundled models yet. Smart Eye L7 VLM — interface only (see Smart Eye table).
- AudioPlaybackCapture bus — interface; demux -> filtered mic fallback.
- Dream mode scheduling — in-memory queue; WorkManager later.

## Halal policy

Locked in core-common: male-only voice, no music generation/use, no
living-being image generation.

## Build

GitHub Actions (ubuntu, JDK 17, Gradle 8.9, NDK 26.1.10909125): unit
tests + assembleDebug, APK artifact + release asset. compileSdk/
targetSdk 35, minSdk 29. AGP 8.5.2, Kotlin 2.0.20, Compose BOM
2024.09.00, Room 2.6.1/KSP, ONNX Runtime 1.20.0.
