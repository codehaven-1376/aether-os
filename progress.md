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
| core-vision-qc | Smart Eye L1-L7 real: tree, takeScreenshot, ML Kit OCR, fusion, grounding, delta, + L7 SmolVLM judge/describer via core-jni-llm. |
| core-jni-llm | + llama.cpp b6500 + libmtmd native VLM (aether_vlm.so, arm64/x86_64), VlmBridge, VlmModelManager (download/size-verify/state), JudgeVerdictParser (tested). |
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


## Local VLM judge (owner order 2026-12-30: "Integrate vlm slot, necessary")

AI-powered agent rule: without a local AI model it can do wrong
things, so SmolVLM-256M-Instruct Q8_0 (175,054,528 B) + mmproj
(103,769,856 B) from ggml-org/SmolVLM-256M-Instruct-GGUF is integrated
for real: llama.cpp pinned b6500 (tag + tools/mtmd C API verified
against the header), mtmd sources compiled directly (their CMake also
declares CLI executables needing the common lib), CPU greedy, 768px
downscale, fresh KV per call. Download on first need, exact-size
check, .part+rename, progress state, one-heavy-model load/free.

Judge wiring in CommandRouter: tap (tree + Smart Eye paths) and
scroll are judged when the model is ready — screenshot + action ->
strict JSON verdict; reject/unparseable = no action + honest reason.
Not ready: background download; only high-confidence reversible
actions proceed (exact-label tap, grounding >=0.8, scroll, open/back/
home), else clarification. Destructive/protected above the judge.
SCREEN_QUESTION intent added (prototypes + LLM classify):
"screen par kya hai" answered by VLM, else visible tree texts +
model state. Halal prompt guard: UI only, never identify people.
Not compile/device-verified yet; CI is the gate. Risks: FetchContent
clone in CI, mtmd/clip compile on NDK 26, SmolVLM JSON discipline at
256M (parser fails closed), judge latency on phone CPU.


## Machine-format judge (owner insight 2026-12-30: visuals as machine format)

VLM judge on pixels is slow; full visuals now travel as data.
ScenePacket (core-vision-qc, pure Kotlin, tested): dictionary-encoded
strings, per-mille quantized bounds, flag + confidence bytes,
deterministic reading-order, delta encoding vs previous frame (only
removed ids + upserted appeared/moved/changed elements + screen hash),
terse text rendering `id|text|x,y,w,h|flags` for model input.
40-element screen: packet <1.5 KB, text <2.5 KB, vs ~3.9 MB raw RGB
768px screenshot (asserted in ScenePacketTest; round-trip + delta
smaller-than-full + tier policy tests included).

Tiered judge in CommandRouter (JudgeTierPolicy, tested): Tier 0
deterministic exact (exact label / known screen hash from past
verified action / grounding >=0.9 with margin) acts in milliseconds,
no model load. Tier 1 default: ScenePacket text + action to local
model text-only via new VlmBridge.generateText / nativeGenerate
(llama_tokenize + decode, greedy, max 40 tokens, vision tower never
runs), strict JSON verdict. Tier 2 pixel VLM only on Tier-1
reject/unsure or <3 packet elements. Model-not-ready behavior
unchanged (background download, high-confidence reversible proceeds,
else clarification). Protected/destructive before all tiers, reflex
gates after; per-tier ms + packet bytes audit-logged. SmartEye
treeFrame() gives the no-screenshot frame for Tier 0/1.
Expected latency: Tier 0 ms, Tier 1 text-only model, Tier 2 pixels
rare. Not compile/device-verified yet; CI is the gate.


## Tier 2 pixel machine format (owner order 2026-12-30: no exact images)

Tier 2 no longer sends the screenshot to the AI. PixelPacket
(core-vision-qc, pure Kotlin over IntArray ARGB, unit-tested): the
eye watches every pixel — <=16-colour palette (histogram-seeded
k-means-lite + coverage), 8x16 tile grid (mean colour, luminance
variance, Sobel-lite edge density, palette index), salient tiles
(high edge/variance or changed) subdivide 2x2 recursively to level 3
(cap 256 tiles) so detail zooms and flat areas stay coarse,
connected-component regions over the salient mask merged with
OCR/tree bounds+text (cap 32), temporal delta vs previous packet
(changed tiles/regions only; video = stream of delta packets).
renderText capped 4 KB (header/palette/regions/salient tiles/changed
ids) vs megabytes of screenshot; renderPreview reconstructs the
palette/tile-mean mosaic preview of the actual image (bounded mean
error asserted). Judge Tier 2: PixelPacket text verdict first
(text-only model), zoom crops only if still unsure (max 3 salient
regions, each <=256px, clear crop rejection decides); full exact
image never sent, including the screen-question path. Audit logs
ms + packet bytes + crop count. Protected/destructive order
unchanged. Not compile/device-verified yet; CI is the gate.


## Worker mesh + byte governor (owner order 2026-12-30: crore bytes, thousands of workers)

Prepared for crore-scale byte flow (1 crore = 10,000,000 B) with
thousands of workers without thousands of threads. WorkerMesh
(core-common, pure Kotlin + coroutines, tested): CPU-core worker
loops +2 spares (CRITICAL judge always has a free loop and pre-empts
the parallelism gate), four priority lanes CRITICAL judge/action >
HIGH perception > NORMAL learning > LOW dream, bounded queues
16,384/lane with backpressure (CRITICAL/HIGH/NORMAL suspend, LOW
overflow drops with WorkerDroppedException), cancellation propagates
from the returned Deferred, per-lane metrics. Tests: 5,000 queued
tasks complete on 4 workers, priority order (critical pre-empts,
then high, then low), LOW drop policy, cancellation, deterministic
mapParallel merge, paused-LOW resume. mapParallel dynamic chunking
(work-stealing-ish), index-ordered merge.

ByteGovernor (core-common, tested): per-lane token bucket
(CRITICAL 64 MB/s, HIGH 32, NORMAL 8, LOW 1), crore-byte acquire
spends in burst slices (no deadlock), 32 MB in-flight cap queues work
and rejects single oversize payloads (chunk instead), <=64 KB
chunked streaming, gzip compress-if-smaller hook, bytes in/out +
throttled-wait metrics per lane.

Wiring: PixelPacket.encodeParallel (tile + zoom + region stats via
mesh HIGH lane; identical packet to sequential, tested),
ScenePacket.encodeParallel (element keying via mesh; byte-identical,
tested), SmartEye capture/OCR/pixelPacket spend HIGH byte budget
under in-flight cap and meter packet bytes out, CommandRouter uses
the parallel paths, dream queue drains on LOW lane only
(drainOnLowLane). ThermalGuard (app) feeds PowerManager thermal
status + battery into pure ThermalPolicy (tested): WARM 3/4 workers,
HOT half + LOW paused + rates x0.5, CRITICAL 1 worker + LOW/NORMAL
paused + rates x0.25, low battery acts HOT unless charging; applied
to shared mesh + governor from MainActivity. Also fixed a pre-existing
RegionRegionDraft typo in PixelPacket that would have broken compile.
Safety order unchanged; no UI changes. Not compile/device-verified
yet; CI is the gate.


## Screen Learning layer (owner order #1, 2026-12-30)

Graph memory is a learning layer, not a trusted archive.
ScreenLearningEngine (core-graph, pure over GraphStore, tested):
memory keyed by package + versionCode (+versionName); ensureVersion
purges the package's screens and edges (including inbound edges) on
version mismatch BEFORE any use, then relearns fresh — stale-version
memory is never routed or tapped from. Revisits reconcile in place
by canonical hash + structural signature: new elements added,
vanished removed, moved/changed updated; hash moves repoint edges
preserving mistake weights; stale edges swept; history capped at
500 screens/package. Trust per screen (lastSeen/seenCount/
changeCount, decay on frequent change); Tier-0 known-screen use in
CommandRouter requires version match + trust >= 0.6, replacing the
old in-memory hash set. Observations learn on WorkerMesh NORMAL
lane. Room schema v2 with destructive fallback justified: graph is a
relearnable cache, never user data. Tests: version purge, add/remove
reconciliation, hash-move edge preservation, trust gating/decay,
stale-edge sweep, codec/signature. Not compile/device-verified yet;
CI is the gate.

## Lacs-position scale (owner question 2026-12-30)

Crore bytes in chunks + 100,000+ positions per task. SpatialIndex
(core-vision-qc, pure Kotlin): uniform per-mille grid, adaptive cell
size, insert/remove/update, atPoint/inRect from overlapped cells,
nearest by expanding-ring search with exact stop condition,
deterministic id ties. GroundingIndex: token inverted index +
sparse feature inverted index (exact dot accumulation from
postings; non-candidates score exactly 0) + spatial focus regions +
bounded top-3 heap; EyeGrounding.resolve switches to the index above
1,024 elements, resolveParallel builds it over WorkerMesh shards,
SmartEye.ground uses the parallel path. EyeFusion.fuseParallel
(spatial overlap pairs in parallel, deterministic replay, identical
to sequential), EyeDelta.diffParallel (shard group + ordered merge),
ScenePacket delta overlap via spatial grid (no O(n^2) scan).
ScenePacket.encodeStream: element Sequence -> blocks -> <=64 KB
chunks through ByteGovernor budget + in-flight cap; decodeStream
reads it back. ScaleTest: spatial vs brute force incl. 100,000
positions + 1,000 nearest queries, grounding index = brute force on
1,000 elements and finds target among 100,000 scoring <5,000
candidates, parallel fusion/delta identical, streaming round-trip,
and a lazily generated 120,000-element stream emitting >=1 crore
bytes in <=64 KB chunks to a discarding sink (nothing held whole).
Limits: queues 16,384/lane, in-flight cap 32 MB, model packet text
cap 80 elements, PixelPacket caps unchanged. Not compile/device-
verified yet; CI is the gate.

## Human-eye identity acting (owner order 2026-12-30: fix coordinates)

"Rokna ni ha fix krna ha, we can't trust on coordinates but if we
process screen elements logos as machine formats that's preview
exact screen so be human eyes type for ai." Implemented:
(1) Identity acting (core-reflex NodeIdentity + matcher, tested):
live node re-resolved fresh at act time, matched by viewId/text/
contentDescription/class with bounds capped at 15% weight; node's
own ACTION_CLICK/LONG_CLICK (clickable-ancestor climb) and largest
scrollable node's ACTION_SCROLL_*; bare icons never match on bounds
alone; kill-switch + protected package/text re-checked in service.
(2) LogoFingerprint (core-vision-qc, pure, tested): dHash + 4x4
colour grid + top-colour signature + 4x4 edge grid + aspect, <100 B
encode/decode, matchScore, multi-scale locate with per-scale
refinement. Python replica verified thresholds before trusting them
(shifted 1.0, scaled 0.99, different logo 0.72 < 0.78 threshold,
sub-crop false matches fixed by colour grid + per-scale refine).
(3) PreviewVerify (pure, tested): mosaic+element-box preview diffed
vs actual pixels, worst cells, refine loop (deeper zoom + tile
budget, <=2 rounds) until preview matches or honestly reports;
PixelPacket.encode gained maxTiles/maxZoomLevel params (defaults
unchanged). (4) CommandRouter wiring: tree tap + tree-sourced Smart
Eye tap + scroll try NODE_ACTION first; coordinate fallback is
eyeVerifiedTap — preview-exact check, OCR crop identity, fingerprint
vs pre-judge reference, relocate by template/OCR search, Tier-2
judge on still-mismatch (model ready), standing not-ready rule
otherwise, fresh-tree identity when no screenshot. Audit logs
method NODE_ACTION/VERIFIED_COORD/RELOCATED + scores. Safety order
unchanged, no UI change, no face recognition. Not compile/device-
verified yet; CI is the gate.

## Canvas virtual node tree (owner order 2026-12-30)

"Canvas games nodes ni ha, is ka btana hal ni, find solution build
something new." CanvasObjectEngine (core-vision-qc, pure Kotlin over
IntArray + PixelPacket context): connected-component segmentation
on colour/edge mask with dominant background removed (sampled grid
caps work on crore-pixel frames), nested components folded into
parents, OCR merged by containment (OCR-only text still becomes a
node), logo fingerprint + role guess (button/text/icon/sprite) +
clickable guess per object. CanvasObjectTracker: fingerprint +
motion-prediction matching, persistent ids, velocity, relations
(above/below/inside/near), delta events
(appeared/vanished/moved/changed). VirtualNode tree exposed as
EyeElements source CANVAS (ScenePacket flag + 'v' render letter,
round-trip tested) so grounding/packet/judge treat canvas like a
node screen. Closed-loop act (CanvasClosedLoop, pure): re-locate by
fingerprint+label in a fresh frame, identity >= 0.72 + preview match
required, dispatch only at the fresh verified object's bounds,
postcondition delta checked by the reflex plan; moved object
re-located never old position, mismatch re-segments bounded then
asks. Honest: OS input is positional at the lowest level; trust is
identity, position is a fresh verified by-product, never stored.
Learning: identityKey role+fingerprint hex feeds graph memory under
package+version (version purge + trust same rules). Wiring:
SmartEye.captureCanvas (protected/kill gated, byte governor,
preview diff), CommandRouter tapOnCanvas when tree+OCR < 3 elements
or grounding misses; judge before act, audit kind/score/previewDiff.
Tests (CanvasObjectEngineTest, synthetic canvas): segmentation +
OCR-labelled button/icon/sprite roles, virtual-node packet
round-trip, OCR-only node, identity tracked across moved frame
(same id, velocity, MOVED event, relations), closed-loop dispatch
at fresh moved bounds, vanished/preview-mismatch re-segment then
ask with zero dispatch. Safety order unchanged, no UI change, no
face recognition. Not compile/device-verified yet; CI is the gate.

## Beat-Skydive limitations + brain layer (owner order 2026-12-30)

"Any another Limitations to beat skydive? find all limitations
Solution building own way." LIMITATIONS.md (repo root): 30
limitations vs Skydive/ideal agent, each with own-way solution +
status built/building/planned-honest/by-design (brain/planning,
own ASR, local LLM, small vision, typing/forms, long-read,
cross-app, notifications, calls/messages, files/photos,
login/captcha no-bypass, payments by-design, setup, battery/heat,
offline, Urdu/dialect, personal memory, deep links, error
recovery, speed, privacy, cost, version drift, canvas/games,
background, multi-tasking, coordinates, small elements, speaker
trust, halal bounds) + honest ceilings. Built top gaps in
app brain package (pure + BrainTest): TaskPlanner (offline clause
decomposition Urdu/Roman/English, search/read patterns, strict
LLM-plan JSON fail-closed, pre/postconditions, bounded replan,
stop cancels, send clauses WAIT_USER), FormBrain (purpose
detection, user-values-only fill plan, verify; password/OTP/card
PROTECTED), LongReadCollector (dedupe overlap, end detection,
caps, extractive answer from collected only), CrossAppWorkflow
(handoff, checkpoint codec preview-only, resume, version+trust
gate, send WAIT_USER), NotificationBrain policy + listener
service + manifest declaration (permission-gated summaries,
protected/OTP never quoted, never auto-reply). Reflex:
UiNodeSnapshot editable/password/hint/inputType, service
performNodeSetText identity ACTION_SET_TEXT refusing password
fields. CommandRouter brainCommand wiring (notifications, form
fill, copy-across, plan execute with judge/gate paths per step,
long-read); safety order unchanged, no UI change. Placeholder
grep clean for new files. Not compile/device-verified yet; CI is
the gate.

## Zero-coordinate verified acting (owner order 2026-12-30)

"Coordinate majboori mein bhi nahi. Is par trust nahi. Verified
trusted app, fastest ever." Built on identity acting (6468fb9) and
canvas virtual tree (0c1966f), reconciled not reverted: fingerprint/
canvas verification kept as seeing only, its coordinate dispatch
removed. GestureEngine + test deleted; grep proof: dispatchGesture /
GestureDescription / GestureEngine appear in no .kt action code (two
comments naming the absence only). ActionPlan carries TargetIdentity
instead of targetBounds; verifiedIdentity replaces verifiedPreBounds;
GestureType swipe values replaced by SCROLL_FORWARD/BACKWARD + RECENTS;
fromJson refuses target_bounds plans and swipe spellings; GBNF grammar
updated to target_identity. PreActionGate checks identity + protected
label instead of bounds.

Routes (IdentityRoutes.kt, pure + tested): NODE_ACTION ->
ANCESTOR_ACTION -> FOCUS_CLICK -> FOCUS_NAV -> SET_TEXT -> INTENT ->
GLOBAL, planned by IdentityRoutePlanner from live capabilities;
identity score below matcher threshold = no route runs. Service
re-resolves live, tries routes in order, audits route+score+latencyMs,
caches winning route per package version + identity signature
(trust-gated lookup, invalidate on version change). IdentityVerifier
scores candidates in parallel on WorkerMesh CRITICAL lane with
deterministic merge identical to sequential. Router: tap/scroll/canvas
paths identity-only; eye verification (preview/OCR/fingerprint/
relocate) is seeing only, then identity plan through the gate; no
route = honest limit + nearest identity route offer, never a tap.
Tests: IdentityRoutesTest (route order, ancestor fallback, mismatch
rejects all, cached route first, plan has no coordinates, coordinate
JSON + swipe refused, cache version/trust gate, parallel = sequential).
Placeholder grep clean (toDouble false positives only). Not compile/
device-verified yet; CI is the gate.

## SecureVault + LoginBrain (owner order 2026-12-30: final login)

"Sary aqdam abi kro we are building final login captchas need to
solve for login app fingerprints etc create a secure way in our
app user paste anything doesn't show to anyone locally proceed by
app decide by ai where what's code or finger need to process like
as your signin credentials works app ask for fingerprint first
time that's optional any app have fingerprint lock app will don't
disturb user fingerprint captured used to add this you should
create own way."

Built app/.../vault + core-common VaultCrypto: `vault add <app>`
masked secure-entry flow (username -> password masked in UI ->
fingerprint opt-in asked first time, optional; cancel word;
voice refused), chat history redacts every secure-entry/vault/OTP
message to `vault •••`, replies/audit never contain values.
Store: per-app entries AES-256-GCM Android Keystore key,
filesDir/vault.json excluded from backup/transfer rules,
write-then-rename, names-only list, delete, no OTP seeds.
Fingerprint opt-in = user-auth-required Keystore key, 30s window
after framework BiometricPrompt BIOMETRIC_STRONG |
DEVICE_CREDENTIAL success (USE_BIOMETRIC permission); Android
returns success/failure only, no fingerprint data captured.
LoginBrain pure decision table: field kinds by identity, screen
states LOGIN_FORM/OTP/CAPTCHA/BIOMETRIC_LOCK/PROTECTED, Fill only
with package-match guard (entry bound to package on first
sighting), protected packages refused, biometric gate flag.
Executor: `vault login <app>` explicit command opens app, fills
username/password by identity, taps login button by identity,
then pauses once for OTP (asked in chat, used once, never
stored) / captcha (user solves, no solving code) / fingerprint
lock (user unlocks, app not disturbed) with 5-min screen watch
and automatic resume; session persistence is the app's own,
trusted-device/passkey acceptance is the user's once. Reflex:
performVaultSetText is the only password-field fill path, guards
kill switch + exact expected package + not protected + live
identity + password-ness match, success only, never read back.
LIMITATIONS #5/#11 + ceiling updated. VaultTest covers parse,
redaction, entry flow/masking/cancel, classification, decision
table incl. package mismatch + protected + captcha/fingerprint/
OTP, fingerprint-option-beside-form not a lock, pause tell-once
+ resume, OTP shape. Not compile/device-verified yet; CI is the
gate.

## PIN/password alternative route (owner order 2026-12-30)

Fingerprint lock screen offering a typed PIN/password option now
goes that way so the user is not disturbed for their finger.
Vault gained an optional app PIN (masked secure-entry step after
password, skip with 'nahi', encrypted with the entry). LoginBrain:
APP_PIN field kind (PIN words / numeric-password inputType, before
PASSWORD), UsePinAlternative decision on BIOMETRIC_LOCK when a
typed alternative label exists and the entry matches the exact
package; pattern-only labels never qualify (shared core-common
PinAlternative list, enforced again in the reflex service's
performVaultAlternativeClick: kill switch + exact package + not
protected + typed-label + fresh identity + node ACTION_CLICK).
Executor taps the alternative by identity once, re-decides, fills
the PIN field from vault PIN (else vault password) via
performVaultSetText; failure falls back to fingerprint pause.
com.android.systemui added to protected packages: device lock
screen PIN is never entered. No pattern drawing, no coordinates,
no lock bypass. VaultTest: PIN kind, label/pattern refusal,
alternative decision + guards (no entry, package mismatch,
biometric gate, systemui refuse), open PIN field fill, entry-flow
PIN step. Not compile/device-verified; CI is the gate.

## SecureVault websites (2026-12-30, owner: "Website code bhi add krskein")

Vault extended from apps to websites. `vault add example.com`
(domain-normalised: scheme/www/port/path stripped, IP and
app names refused) saves a web entry under `web:<domain>` key;
list/delete/login accept any spelling of the same domain.
`vault login example.com` opens https://example.com in the
browser; LoginBrain.decideWeb fills by identity only when the
FIRST visible domain (address bar / WebView title, tree order
before page content) matches the entry domain or a subdomain.
Mismatch refuses, lookalike (embedded domain, hyphen/affix,
edit-distance) refuses with a Hoshiyar warning naming it, no
visible domain = no fill, real domain only in page links does
not save a phishing page. Password only into password field,
biometric gate when bound, OTP once with domain re-verified
before fill, captcha pause/user-solves/resume, PIN/password
alternative route via existing LoginBrain table. Web entries
never bind to a browser package (store.bindPackage skips
domain entries); domain persisted as vault.json "dom".
VaultWebTest: normalise, entry-key unification, match/
lookalike, extraction order, web decision table incl.
phishing-link and PIN-alternative cases. Not compile/device-
verified; CI is the gate.

## Pattern route, identity way (2026-12-30)

Owner order: find/invent a pattern way so the user is not
disturbed for their finger per app. Built: PatternBrain (pure,
tested) — dot-sequence parse/validate (4-9 dots, no repeats),
3x3 dot-grid detection from accessibility/virtual nodes with
distinguishing-identity requirement, sequence-to-dot-identity
mapping, verdict table. Vault stores pattern encrypted in the
secret (`pat`), metadata `hasPattern` only; entry flow asks
masked pattern step and forces fingerprint binding (finger once
authorises vault, agent does pattern after). LoginBrain
UsePatternAlternative + PATTERN_LOCK state; executor opens grid
via app's own pattern button identity tap, biometric gate,
ONE attempt connecting dots via performVaultPatternDot (each
dot's own accessibility focus/click, exact package, never
protected/systemui/keyguard), unlock-delta verify, failure
stops with no retry. Honest limit: dots must expose identity
actions with distinguishing identities; single canvas pattern
view falls back to PIN/password alternative or user finger.
No coordinate drawing, no dispatchGesture. PatternRouteTest:
parse, mapping, identical/non-clickable dots refused, canvas
no-dots, verdict table (app allowed, device lock/protected/
unbound/no-pattern refused), decision + entry-flow forcing.

## SecureVault 2 locks app/web (2026-12-30, owner order)

"2 locks hon app/web. Web k lye website URL passwords
username/email/number etc... App k lye only app name & user ka
draw ki gyi pattern or password or pin." VaultLockKind WEB/APP
+ VaultUnlockMethod PATTERN/PASSWORD/PIN on entry metadata;
legacy entries (no kind on disk) derive WEB from domain else
APP, preserved. Commands: `vault add web <url>` /
`vault add app <name>` (+ login/delete kind words), legacy
`vault add <label>` inferred. WEB flow: identifier
(username/email/number), password, optional PIN, fingerprint
opt-in. APP flow: unlock choice, then drawn pattern on 3x3
grid UI in chat (PatternCapture draw-twice confirm, mismatch
restarts, typed dot numbers masked fallback, sequence never in
chat/history/audit, always fingerprint-bound) or password or
PIN. List shows kind + name only. LoginBrain/PatternBrain
guard separation: WEB only matching domain, APP only matching
package, pattern only APP. VaultLockKindTest: kind parse +
legacy compat, migration derivation, web flow, pattern
draw/confirm/mismatch, invalid capture, guard separation.
Existing VaultTest/VaultWebTest updated to 2-lock flow/list.
Not compile/device-verified; CI is the gate.

## CI compile fix + final build zip (2026-12-30)

Bootstrap #4 failed in an older OcrTextEngine.kt (unresolved
Task/block). Current tree has OcrEngine.kt; hardened it: explicit
suspendCancellableCoroutine<Text?> with Text import, ML Kit
Task<Text> bridged only via success/failure/cancel listeners
(no direct Task reference, cancel can no longer hang), block/line
iteration over result.textBlocks verified against ML Kit 16.0.1
API (Text.Line.confidence exists). Repo-wide scan: no duplicate
top-level declarations per package, all com.aetheros imports
resolve (R generated), manifest classes exist, all XML parses,
external imports covered by module dependencies, unit tests use
no Android/org.json stubs. Accessibility config
canPerformGestures=false to match zero-coordinate acting.
Not compile/device-verified locally; CI is the gate.
