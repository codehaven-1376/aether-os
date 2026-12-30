# AETHER-OS progress

Date: 2026-12-30. Repo tree: `~/workspace/aether-os/repo/` (GitHub:
codehaven-1376/aether-os, parent pushes; coordinator did not push).

## Module status

| Module | Files | Status |
|---|---|---|
| app | 14 | Code-complete: 5 tabs (Home, Control, Voice, Sense, AI; related screens behind segmented switches), HUD, panic, MediaProjection 1-frame, WebView manual, audit log |
| core-reflex | 20 | Code-complete: service, canonicalizer, Zobrist, gates, verifier, gestures, kill-switch, 27 tests |
| core-graph | 11 | Code-complete: Room, Dijkstra, mistake memory, cosine, 14 tests |
| core-voice | 11 | Code-complete: ASR, intent prefetch, 2-stage gate (ECAPA interface-only fail-closed), demux |
| core-vision-qc | 7 | Code-complete: real metrics + histogram; VLM interface-only |
| core-jni-llm | 11 | Code-complete: C++20 JNI host-verified, model pool budgets, strict parser, GBNF |
| core-lab | 10 | Code-complete: sensors, FFT, probe, chirp, physics guardrail |
| core-swarm | 11 | Code-complete: 5 API clients, Keystore keys, rate queue, tournament, dream queue |
| core-common | 8 | Landed by parent: contract, protected zones, audit, halal policy, Keystore crypto, tests |
| root config + CI workflow | 6 | Landed by parent: settings, root build, version catalog, gradle.properties, android.yml, .gitignore |

Total present: 95 files (+ README.md, progress.md). XML: 10 files, all
well-formed (python ElementTree). TODO/FIXME/lorem/coming-soon grep: clean.
Local Gradle cannot run in this VM (JVM TCP intercept + toolchain deleted);
GitHub Actions is the compile gate. Nothing is compile-verified yet.

## Blocker — resolved

Parent landed core-common + root config + CI workflow against the contract
below (kept for reference). GBNF gesture names aligned to the wire format
(tap/long_press/swipe_up/swipe_down/back/home).

## UI audit (owner laws: one primary action, no placeholder, no extra explanation)

| Screen | Primary action | Placeholder check | Explanation-cut check |
|---|---|---|---|
| Home | PANIC STOP (64dp) | Pass — real status/audit only | Pass — short labels |
| Reflex | Refresh snapshot | Pass — real snapshot/hash | Pass |
| Graph | Refresh | Pass — real Room counts | Pass |
| Voice | Start listening (real ASR) | Pass — ECAPA honest "Model not installed" | Pass |
| Vision | Pick image (real metrics) | Pass — synthetic demo removed | Pass |
| Lab | Start live readings | Pass — live accelerometer + FFT on real samples | Pass |
| Swarm | Send (real API call, Keystore key) | Pass — honest errors | Pass |
| Settings | Check models | Pass — honest not-installed status | Pass |

Theme: dark, one teal accent, 56dp+ targets, single column, no nested
card mazes, text-only tab labels (no icons dependency). Re-audit after
first CI/device run; empty states handled in code but not device-verified.

## Next

1. ~~Parent lands core-common + root config + workflow~~ done.
2. Push to codehaven-1376/aether-os, CI fix-loop until green APK.
3. Device test: accessibility enable, snapshot, kill-switch layers,
   protected-app block, ASR, picked-image metrics, live sensors, swarm call.
