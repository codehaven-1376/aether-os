# AETHER-OS progress

Date: 2026-12-30. Repo tree: `~/workspace/aether-os/repo/` (GitHub:
codehaven-1376/aether-os, parent pushes).

## Final UX cut (owner order, 2026-12-30)

No PANIC STOP button (user stops by voice, in any words — semantic
understanding, no fixed phrases). No Setup/Reflex/Graph/Vision/Lab/log/
activity screens. First start asks all needed permissions; a later-off
permission shows one minimal line. Real speaker voice model added.
Everything else backend. User sees only: chat, old chats list,
voice-call start. Phone runs by voice and by text.

## Module status

| Module | Status |
|---|---|
| app | Final UX: Permissions gate, Chats, Chat, Voice call only. ChatStore (filesDir JSON), CommandRouter (semantic: LLM JSON classify -> offline prototype-embedding classifier -> clarification when unsure), HUD overlay + notification STOP backend. Screens.kt and PanicOverlay.kt deleted. |
| core-reflex | Unchanged backend: service, canonicalizer, Zobrist, gates, verifier, gestures, kill-switch, tests |
| core-graph | Unchanged backend: Room, Dijkstra, mistake memory, cosine, tests |
| core-voice | + real CAM++ speaker verification: Fbank (kaldi 80-mel + CMN, unit-tested), OnnxSpeakerVerifier (model download on first use, exact-size check, enrollment embedding on device, cosine threshold 0.55, fail-closed). ONNX Runtime Android 1.20.0. KeywordIntentPrefetch kept for internal gate only, not user-facing. |
| core-vision-qc | Smart Eye L1-L6 real (tree, takeScreenshot API30+, ML Kit OCR 16.0.1 bundled, fusion IoU dedupe, grounding cosine+clarification, temporal delta; unit tests), L7 VLM interface-only honest null. Router tap fallback wired, protected/kill-switch checks unchanged. |
| core-jni-llm | Unchanged backend |
| core-lab | Unchanged backend |
| core-swarm | Unchanged backend; router uses it for LLM intent classification + answers |
| core-common | Unchanged: contract, protected zones, audit, halal policy, Keystore crypto |

Speaker model: 3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx
from sherpa-onnx release `speaker-recongition-models`, 28,281,165 bytes,
URL verified with curl -I + full download size match 2026-12-30.
Downloaded on first voice call into filesDir/models, size-checked,
partial files discarded and retried next call.

Local Gradle cannot run in this VM (JVM TCP intercept + toolchain
deleted); GitHub Actions is the compile gate. Nothing in this cut is
compile- or device-verified yet.

## UI audit (owner laws: simplest, no placeholder, no extra explanation)

| Screen | Primary action | Placeholder check | Explanation-cut check |
|---|---|---|---|
| Permissions | Allow (per missing permission) | Pass — real permission state only | Pass — labels only; later-off is one line |
| Chats | Open chat / new chat / voice call | Pass — real stored chats | Pass — title + last message + date |
| Chat | Send / voice call | Pass — real messages, real actions | Pass — no helper text |
| Voice call | Speak naturally / End fallback | Pass — live transcript, honest model/verify notes | Pass — status line only |

No fixed commands anywhere in UI or router: user speaks naturally,
meaning is classified (LLM JSON when a key is saved, offline
prototype-embedding otherwise), unclear meaning asks for clarification.

## Next

1. Push, CI fix-loop until green APK.
2. Device test: permission gate flow, chat persistence, voice enroll ->
   verify, natural stop/open/tap/scroll in Roman Urdu + English,
   protected-app block, swarm classify + answer with owner key.

## Smart Eye (owner order 2026-12-30: "make our aether-os smart eye")

Layered on-device eye vs Skydive-style cloud pixel vision: L1 semantic
tree (real), L2 AccessibilityService.takeScreenshot API 30+ with
canTakeScreenshot config (real, honest null), L3 ML Kit OCR bundled
offline (real), L4 fusion EyeElement IoU>0.5 tree-wins (real, tested),
L5 grounding semantic cosine threshold+clarification (real, tested),
L6 temporal delta appeared/disappeared/moved (real, tested), L7 VLM
interface only (SmolVLM-256M/500M, Qwen2.5-VL-3B Q4 candidates,
one-heavy-model rule, returns null). CommandRouter.tapByText falls
back to Smart Eye when tree search fails; protected checks + kill
switch unchanged; UI unchanged. No face recognition/identification.
Not compile/device-verified yet; CI is the gate.
