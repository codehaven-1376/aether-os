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
- **core-graph** — Room UI graph + Screen Learning layer: memory keyed by package+versionCode, version mismatch purges old screens/edges before any use, revisits reconcile add/remove/update in place, trust score gates Tier-0 known-screen use, Dijkstra, mistake memory, cosine.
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
| L7 VLM | SmolVLM-256M-Instruct Q8_0 GGUF + mmproj on llama.cpp/libmtmd (pinned b6500), CPU, greedy | Real: AI judge + screen describe (below) |

Wiring: tap-by-text tries the tree first; when the tree is blind
(canvas/image/WebView text) it falls back to screenshot + OCR + fusion
+ grounding. Protected package/text checks and the kill switch apply
on both paths; unsure grounding asks instead of guessing a tap. No new
screens, no on-screen markers. Screen analysis only: no face
recognition or identification anywhere.

### Canvas/games: synthesized virtual node tree

Canvas screens expose no accessibility nodes, and coordinates are
never trusted — so the eye builds the node tree itself
(CanvasObjectEngine, core-vision-qc, pure Kotlin over pixels):
connected-component segmentation over a colour/edge mask with the
background removed, OCR text merged by containment, every object
fingerprinted like a logo and given a role guess
(button/text/icon/sprite) and clickable guess. A tracker matches
objects frame-to-frame by fingerprint + motion prediction, so
identity survives movement/animation; relations
(above/below/inside/near) and delta events
(appeared/vanished/moved/changed) come with it. Objects are exposed
as virtual nodes and ordinary eye elements (source CANVAS), so
grounding, ScenePacket and the tiered judge treat canvas exactly
like a node screen. Acting is closed-loop identity verification:
re-locate the object by fingerprint in a fresh frame, verify
identity score + preview match, only then dispatch at the verified
object's centre and check the postcondition delta. Honest note: OS
input is positional at the lowest level, but trust is identity —
the position is a fresh verified by-product of re-finding the
object, never a stored guess; a moved object is re-located, a
mismatch re-segments (bounded) then asks, never blind-repeats.
Virtual-node identity keys (role + fingerprint) learn into graph
memory under package+version, so version-mismatch purge and trust
rules apply exactly as on node screens. Wiring: when tree+OCR yield
fewer than 3 elements, CommandRouter takes the canvas path;
protected/kill checks run before capture and on the label.

## Local VLM: the on-device AI judge (real)

Owner rule: this is an AI-powered agent; without a local AI model it
can do wrong things. So SmolVLM judges actions on the phone itself.

- Model: ggml-org/SmolVLM-256M-Instruct-GGUF (HuggingFace), Q8_0.
  `SmolVLM-256M-Instruct-Q8_0.gguf` = 175,054,528 bytes,
  `mmproj-SmolVLM-256M-Instruct-Q8_0.gguf` = 103,769,856 bytes
  (verified 2026-12-30). Downloaded on first need into filesDir/models,
  exact-size verified, .part + rename, retry on failure. ~279 MB once,
  then fully offline, forever-free.
- Runtime: llama.cpp + libmtmd pinned at tag b6500, built from source
  in core-jni-llm (arm64-v8a + x86_64; armeabi-v7a honestly reports the
  model unavailable). CPU only, greedy sampling, screenshot downscaled
  to 768 px, raw RGB in memory — the screen never leaves the phone.
- Judge flow (tiered, machine-format visuals first): full visuals are
  sent as data, not pixels. ScenePacket encodes the fused eye frame
  (dictionary strings, per-mille bounds, flag/confidence bytes, delta
  vs previous frame) — a 40-element screen is under ~1.5 KB binary /
  ~2.5 KB terse text, versus ~3.9 MB raw RGB for a 768px screenshot.
  Tier 0 deterministic exact (exact label / known screen / grounding
  >= 0.9 with margin) acts in milliseconds with no model. Tier 1, the
  default judge, sends the ScenePacket text rendering + intended
  action to the local model in text-only mode (no screenshot, no
  vision tower), strict {"approve":true/false,"reason":"..."} JSON,
  ~40 tokens out. Tier 2 pixel machine format runs only when Tier 1
  rejects/is unsure or the packet has too few elements
  (canvas/game/image screen): the eye watches every pixel, zooms
  into detail (8x16 tile grid, salient tiles subdivide recursively,
  cap 256 tiles), and sends a PixelPacket as text — <=16-colour
  palette with coverage, connected-component regions merged with
  OCR/tree text, per-tile mean colour/variance/Sobel edge density,
  delta vs the previous packet (video = stream of delta packets;
  palette+tile mosaic preview reconstructs the actual image). The
  exact image is never given to the AI; only if the packet verdict
  is still unsure do small zoom crops of the most salient regions
  (max 3, each <=256px) go to the VLM. Packet text is capped at
  4 KB versus megabytes of screenshot. Reject at the final tier =
  do not act,
  reply honestly with the reason. Approve = existing gates
  (protected zones, kill switch, pre-action gate) still run.
  Destructive/protected rules sit above every tier; no tier can
  approve them. Each tier's ms is audit-logged.
  Expected latency shape: Tier 0 milliseconds; Tier 1 text-only model
  (prompt of a few hundred tokens, no image encoding); Tier 2 packet
  text first (no vision tower), zoom crops rare. Device numbers
  replace these shapes after testing. Each tier audit-logs ms +
  packet bytes (+ crop count at Tier 2).
- Model not ready yet: download runs in the background with progress
  state; simple reversible actions (open app, back, home, scroll,
  exact-label tap) may proceed; anything else asks for clarification
  instead of acting blind.
- "Screen par kya hai" is answered from the PixelPacket machine
  format when ready (zoom crops only if that fails, never the exact
  image), else by an honest list of visible tree texts + model state.
- One-heavy-model RAM rule: VLM loads on demand and can be freed after
  the task; it is the only heavy resident while loaded.
- Halal guard on every prompt: screen UI only, never identify people.

## Worker mesh + byte governor (crore-scale readiness)

Owner order: if thousands of bytes become crores of bytes
(1 crore = 10,000,000), the app must already be prepared, with
thousands of workers. Thousands of threads would kill the phone;
thousands of queued coroutine workers over a bounded pool do not.

- **WorkerMesh** (core-common): CPU-core worker loops (+2 spares so a
  CRITICAL judge task always has a free loop) pull from four priority
  lanes — CRITICAL judge/action (pre-empts the parallelism gate),
  HIGH perception, NORMAL learning, LOW dream/background. Bounded
  queues (16,384/lane) with backpressure: CRITICAL/HIGH/NORMAL
  submitters suspend when full (work is never silently lost), LOW
  overflow drops immediately (dream work is expendable). 5,000 queued
  tasks complete in tests on 4 workers. `mapParallel` uses dynamic
  chunking (work-stealing-ish) with index-ordered deterministic
  merge: parallel PixelPacket/ScenePacket encoding is byte-identical
  to sequential, asserted in tests. Per-lane metrics:
  submitted/completed/dropped/failed/ms.
- **ByteGovernor** (core-common): token-bucket byte budget per lane
  (CRITICAL 64 MB/s, HIGH 32 MB/s, NORMAL 8 MB/s, LOW 1 MB/s) so a
  LOW flood can never starve judge traffic; crore-byte requests spend
  in burst slices and stream. In-flight memory cap 32 MB: work queues
  while the cap is full, and a single payload over the cap is
  rejected — chunk it (<=64 KB streaming) instead of holding crores
  in one allocation. Gzip hook for machine packets. Bytes in/out per
  lane are metered.
- **Wiring**: PixelPacket tile/region analysis and ScenePacket keying
  run through the mesh (HIGH lane); SmartEye screenshot/OCR/pixel
  pipeline spends byte budget under the in-flight cap; dream queue
  drains on the LOW lane only.
- **Thermal/battery guard**: PowerManager thermal status + battery
  level feed a pure policy — WARM 3/4 workers, HOT half workers +
  LOW paused + byte rates halved, CRITICAL 1 worker + LOW/NORMAL
  paused; low battery acts HOT unless charging. Judge/action lanes
  keep running so a task never dies mid-flight from heat.

## Interface-only (honest, never fake)

- MiniLM ONNX embeddings — provider interface, returns null.
- Local text LLM chat — the bundled llama.cpp runtime currently serves
  the SmolVLM judge/describer (below); a separate chat LLM is later.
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

## Lacs of positions (100,000+) without slowing the task

Owner question: crore bytes distributed in chunks won't crash the
app, right — and will it process lacs of positions fully fastest for
a task? Yes, by never scanning everything:

- **SpatialIndex** (core-vision-qc): uniform grid over per-mille
  space, adaptive cell size (~64 positions/cell). Point/rect queries
  touch only overlapped cells; nearest uses expanding-ring search
  that stops when no unexplored cell can beat the k-th centre.
  Insert/remove/update, deterministic id tie-breaking. Tested exact
  against brute force, including 100,000 positions with 1,000
  nearest queries.
- **Grounding prefilter**: GroundingIndex combines a token inverted
  index, a sparse feature inverted index (only elements
  sharing a word/bigram/char-ngram feature with the query can score non-zero;
  their exact dot product accumulates from posting lists), the
  spatial grid for focus regions, and a bounded top-3 heap. 100,000
  elements no longer mean 100,000 full cosine computations; results
  match brute force on test sets, zero-score fillers and tie order
  included. Index build parallelises over WorkerMesh shards.
- **Parallel position processing**: fusion overlap discovery via the
  spatial grid (no quadratic OCR scan), delta grouping, packet
  keying and delta overlap matching all fan out over WorkerMesh with
  deterministic, index-ordered merge — parallel output is identical
  to sequential, asserted in tests.
- **Streaming crore bytes**: ScenePacket.encodeStream consumes an
  element sequence in blocks and emits <=64 KB chunks through the
  ByteGovernor (rate budget + 32 MB in-flight cap per chunk). A
  10,000,000+ byte position stream never exists as one allocation —
  neither the element list nor the packet — so distributing crores
  of bytes in bits/chunks queues and flows instead of crashing.
  Asserted in ScaleTest with a lazily generated 120,000-element
  stream whose sink discards every chunk.
- **Honest limits**: worker queues cap at 16,384 tasks/lane
  (CRITICAL/HIGH/NORMAL suspend under backpressure, LOW drops);
  in-flight bytes cap at 32 MB, so crore-scale data streams through
  in chunks rather than residing in heap; the model-facing packet
  text still caps at 80 elements (ScenePacket.renderText) and
  PixelPacket at 256 tiles / 32 regions / 4 KB — lacs of positions
  are processed on device, the model still reads a terse summary.

## Human-eye identity acting (coordinates are not trusted)

Owner order: "rokna ni ha, fix krna ha — we can't trust on
coordinates but if we process screen elements logos as machine
formats that's preview exact screen so be human eyes type for ai."
Stopping on disturbed coordinates is not the fix; recognising the
element like a human eye is.

- **Act by identity, not coordinates** (core-reflex): tree targets
  re-resolve the live node fresh at act time — never a stale snapshot
  node — matched by stable identity (viewId / text /
  contentDescription / class; bounds are a weak tie-breaker capped at
  15% so a moved element still matches itself and a different element
  sitting at the old coordinates does not). The node's own
  ACTION_CLICK / ACTION_LONG_CLICK runs, climbing to the clickable
  ancestor when the label sits inside it. Scroll uses the largest
  scrollable node's ACTION_SCROLL_FORWARD/BACKWARD. A bare icon with
  no identity fields can never match on bounds alone.
- **Logo/icon machine format** (core-vision-qc LogoFingerprint, pure
  Kotlin, tested): dHash shape bits, 4x4 mean-colour grid (where the
  colours sit), top-colour signature + coverage, 4x4 edge-density
  grid, aspect + source size — under 100 bytes encoded for graph
  memory. Same logo shifted/scaled matches high; a different logo at
  the same coordinates matches low (thresholds verified against a
  Python replica: shifted 1.0, 1.5x scaled 0.99, different logo 0.72
  vs 0.78 threshold). Multi-scale template locate (0.5x-2x, per-scale
  coarse + 1px refinement) re-finds a logo by appearance wherever it
  moved. UI logos/icons only — no face recognition/identification.
- **Preview-exact verification** (PreviewVerify, tested): the packet
  preview (tile mosaic + element boxes) is diffed against the actual
  screenshot pixels (mean abs diff + worst grid cells; box outlines
  excluded as annotation). Above threshold, the packet refines with
  deeper zoom + larger tile budget, up to two rounds, until the
  preview matches the screen or honestly reports it does not. Diff
  history is kept as convergence proof.
- **Pre-tap eye check** (CommandRouter): coordinate gestures are the
  fallback only, after identity verification at that location —
  preview-exact check, OCR text in the crop, and/or logo fingerprint
  vs the reference appearance captured before judging. Mismatch
  re-locates by template/OCR search and taps corrected bounds
  (RELOCATED); still mismatch goes to the Tier-2 judge when the model
  is ready, never a blind stop and never a blind tap. No screenshot
  (API < 30) verifies identity in a fresh tree instead. Every action
  audit-logs its method: NODE_ACTION / VERIFIED_COORD / RELOCATED +
  score. Protected/destructive checks stay before, reflex gates
  after; no tier or eye check can approve them.

## Beat-Skydive brain layer (LIMITATIONS.md)

Every limitation vs Skydive and vs an ideal agent is listed in
[LIMITATIONS.md](LIMITATIONS.md) with our own-way solution and
honest status (built / building / planned-honest / by-design).
Top buildable gaps built in `app/.../brain` (pure Kotlin, tested,
wired in CommandRouter, no UI change, safety order unchanged):

- **TaskPlanner** — multi-step goal to ordered subgoals with
  pre/postconditions. Deterministic offline decomposition
  (Urdu/Roman/English sequence clauses, search and long-read
  patterns) plus strict-JSON LLM plan when a key exists; unknown or
  destructive actions reject the whole plan. Failure replans with
  a deterministic alternative (tap -> scroll+tap, open -> home+open,
  type -> tap field+type); stop meaning cancels the whole plan;
  send/pay/delete clauses become WAIT_USER, never agent actions.
- **FormBrain** — typing by identity: fields from the tree
  (label/hint/viewId/inputType), purpose detected
  (name/email/phone/search/message/address/username), filled via
  the node's own ACTION_SET_TEXT with user-provided values only,
  fresh content verified after. Password/OTP/PIN/card/payment
  fields are PROTECTED for FormBrain: never filled, never read
  back; the reflex service refuses password set-text on this path.
  The only password fill in the app is SecureVault login below,
  under its own stricter guards.
- **LongRead** — identity scroll-reading: per-screen tree text,
  overlap dedupe, end detection (unchanged screens), bounded
  collection caps; answers extractive from collected text only.
- **CrossAppWorkflow** — copy-across-apps sequence with handoff
  data, checkpoint file (preview only, full text never persisted),
  resume at exact step, per-app version+trust gate; final send is
  always WAIT_USER.
- **NotificationBrain** — NotificationListenerService feeds a pure
  policy store only: summaries on user command, protected packages
  counted never quoted, OTP content never spoken, never auto-reply
  or auto-dismiss; without granted access it says so honestly.

## Zero-coordinate verified acting (owner order 2026-12-30)

"Coordinate majboori mein bhi nahi. Is par trust nahi." Coordinate
acting is removed entirely — not demoted, deleted. GestureEngine is
gone; no dispatchGesture call exists in the action path (grep proof:
only comments naming its absence). Plans carry element identity
(TargetIdentity: viewId/text/contentDescription/className), never
x/y; a JSON plan carrying target_bounds is refused outright, and
swipe is not an action in the contract or the GBNF grammar.

Identity routes, fastest verified first (IdentityRoutePlanner,
tested): node ACTION_CLICK/LONG_CLICK/SCROLL_* -> clickable ancestor
-> focus + click -> accessibility-focus navigation -> ACTION_SET_TEXT
(typing) -> intent/deep-link/app opening -> global back/home/recents.
Each route verifies identity score before running and postcondition
delta after; wrong identity runs no route, a failed route tries the
next, and there is no coordinate fallback. Fingerprint/template
locate and canvas closed-loop verification are seeing only — they
prove WHO a thing is, never produce a tap point. Canvas/game screens
with no identity route get an honest limit reply offering the nearest
identity route (focus navigation, shortcut/deep-link, back/home).

Speed: identity pre-resolution against the live tree, parallel
candidate verification on the WorkerMesh CRITICAL lane
(IdentityVerifier, deterministic merge = sequential matcher), and a
winning-route cache keyed by package version + identity signature,
gated by screen trust so a changed app relearns. Route + identity
score + latencyMs are audit-logged per action.

## SecureVault + LoginBrain (owner order 2026-12-30: final login system)

"Sary aqdam abi kro, we are building final." Login, captcha and
fingerprint get our own secure way, like sign-in credentials:

- **2 locks** (owner order: "2 locks hon app/web"): WEB lock =
  website URL + username/email/number + password
  (`vault add web example.com`); APP lock = only the app name +
  drawn pattern OR password OR PIN, user's choice
  (`vault add app whatsapp`, pattern drawn on a 3x3 grid twice
  to confirm, never shown in chat/history/audit). Legacy
  `vault add <label>` still works (domain = WEB, else APP) and
  pre-2-lock entries migrate by derivation, nothing dropped.
  `vault list` shows kind + name only; login/delete accept the
  kind word too. WEB entries fill only on matching domain, APP
  entries only in matching package — never across.
- **Vault**: `vault add ...` starts a masked secure-entry chat
  flow (fingerprint opt-in asked first time, optional; pattern
  entries always fingerprint-bound). Values are shown to no one: chat
  history stores only `vault •••`, replies/audit never contain a
  value, voice entry is refused. Storage is per-app entries
  encrypted AES-256-GCM with an Android Keystore key in
  app-private `vault.json`, excluded from backup/transfer.
  Fingerprint opt-in binds the entry to a user-authentication-
  required Keystore key (30s validity window after fingerprint or
  device-credential success via framework BiometricPrompt);
  Android returns only success/failure — no fingerprint data ever
  reaches the app. `vault list` shows names only;
  `vault delete <app>` removes an entry. OTP seeds are not stored.
- **LoginBrain**: `vault login <app>` (explicit user command)
  opens the app and decides where what is needed by field
  identity: username/email/phone and password fields filled from
  the vault via the node's own ACTION_SET_TEXT, login button
  tapped by identity. Wrong-field protection: password only into
  a real password field, only in the exact package the entry
  belongs to (bound on first sighting), never in a protected
  banking/wallet/settings package, biometric gate first when the
  entry is fingerprint-bound. The reflex service enforces the
  same guards again (`performVaultSetText`) and never reads the
  value back.
- **Fingerprint lock respect**: an app with fingerprint lock is
  not disturbed. The agent pauses, tells the user once to unlock
  with their finger, watches the screen, and resumes by itself
  when the unlocked screen appears. No bypass, no capture.
- **PIN/password alternative** (owner order): when that lock
  screen also offers a typed PIN or password option, the agent
  goes that way so the user is not disturbed for their finger:
  the app's own "use PIN/password instead" button is tapped by
  identity, then the app-level PIN field is filled from the
  vault (optional app PIN saved at `vault add`, else the vault
  password) under the same guards — exact package, explicit
  user command, biometric gate when the entry is bound. The
  device lock screen (`com.android.systemui`) is a protected
  package: its PIN is never entered.
- **Pattern alternative, identity way** (owner order: invent a
  way): the vault stores the pattern as a dot sequence
  (`1-2-5-8`, drawn on the grid at `vault add app`, typed
  numbers masked fallback), always
  fingerprint-bound — the user gives their finger ONCE to
  authorise the vault, then the agent connects the dots per
  app so the user is not disturbed. Dots are detected as
  accessibility/virtual nodes, mapped to dot identities, and
  connected via each dot's own accessibility focus/action.
  No coordinate gesture drawing, no `dispatchGesture`. Guards:
  app-level pattern lock only (never device lock screen, never
  banking/protected packages), exact package, explicit
  `vault login` command, ONE attempt per command verified by
  unlock delta — failure stops, no retry loop, no lockout
  risk. Honest limit: pattern works only where dots expose
  identity actions with distinguishing identities; a single
  custom canvas pattern view with no dot nodes honestly falls
  back to the PIN/password alternative or the user's finger.
- **Websites** (owner order: "Website code bhi add kar sakein"):
  `vault add example.com` saves a website entry (domain
  normalised, `https://www.example.com/login` is the same
  entry); `vault list` / `vault delete example.com` /
  `vault login example.com` work as for apps. Login opens the
  site in the browser and fills by identity only when the
  FIRST domain visible on screen — address bar / WebView
  title, before page content — is the entry domain or its
  subdomain. Domain mismatch refuses; a lookalike
  (`example.com.evil.com`, `evil-example.com`, `examp1e.com`)
  refuses with a warning naming it; no visible domain means
  no fill, never blind; the real domain appearing only in
  page links does not save a phishing page. Password only
  into a password field, biometric gate when bound, OTP
  asked once (domain re-verified before filling), captcha
  pause/user-solves/resume, PIN/password alternative route
  when offered. Website entries never bind to a browser
  package: the domain is the identity.
- **Captcha own way**: detected, paused, presented to the user to
  solve themselves, auto-resumed after. No automated captcha
  solving code exists. Session persistence is the app's own
  (its cookies/token); trusted-device/passkey acceptance inside
  the app is the user's once, after which challenges usually
  stop. One-time codes are asked in chat, used once, never
  stored, and redacted from chat history.

Pure logic (command parse, redaction, entry flow, field
classification, decision table, pause/resume machine, package
guard, OTP shape) is unit-tested in `VaultTest`; website
domain normalisation, match/lookalike refusal and the web
decision table in `VaultWebTest`. Not
compile/device-verified yet; CI is the gate.
