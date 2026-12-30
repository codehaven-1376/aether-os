# Limitations vs Skydive — and our own-way solutions

Skydive shape: cloud AI agent watching live video of a desktop,
clicking pixels, strong cloud brain, paid, Mac/desktop focus, no
setup. AETHER shape: on-device Android, identity acting, machine
formats, Urdu voice, $0. This file lists every limitation we know
against Skydive and against an ideal agent, the solution we build
our own way, and an honest status. Status words: **built** (code +
tests in tree, CI/device still the gate), **building** (partial),
**planned-honest** (not built; no pretending), **by-design** (a
refusal that stays).

Nothing in this repo is compile/device-verified until CI and the
owner's phone say so.

| # | Limitation | Skydive / ideal | Our own-way solution | Status |
|---|---|---|---|---|
| 1 | Brain / multi-step planning | Cloud frontier model plans long tasks | TaskPlanner: deterministic offline decomposition (Urdu/Roman/English clauses) + strict-JSON LLM plan when a key/model exists, pre/postconditions per step, replan on failure, stop meaning cancels the whole plan | built |
| 2 | ASR is Google's speech service, not ours | Cloud ASR, many languages | Own on-device ASR (SenseVoice-class) is the route; today Google recognizer ur-PK with honest note, partial results, speaker gate in front | planned-honest |
| 3 | Local LLM inference | Cloud brain always awake | SmolVLM-256M judge/describer on device (llama.cpp); general local LLM chat still thin — swarm key optional, never required | building |
| 4 | Vision model is small (256M) | Frontier vision reads anything | Machine formats carry exact structure so the small model judges meaning, not pixels; Tier0/1/2 judge; preview-exact verification; zoom crops only on doubt | built |
| 5 | Typing / forms | Types anywhere by pixel focus | FormBrain: fields found by identity, purpose detected (name/email/phone/search/message), ACTION_SET_TEXT, user-provided values only, content verified after; password fields only via SecureVault login (#11), OTP asked once never stored, payment never touched | built |
| 6 | Scroll-reading long content | Watches video, reads as it scrolls | LongRead: identity scroll, per-screen tree/OCR text, overlap dedupe, end detection, answer/summarize from collected text only | built |
| 7 | Cross-app workflows | One desktop, one session | CrossAppWorkflow: steps across apps with handoff data, checkpoint/resume, per-app version+trust check before acting | built |
| 8 | Notifications | Sees desktop notifications | NotificationBrain: listener service, read only with permission, summarize, act only on user command, never auto-reply | built |
| 9 | Calls / messages | Desktop apps only | Open + prepare by identity; sending stays destructive-class: verified owner + explicit confirm, never silent auto-send | building |
| 10 | Files / photos | Full filesystem access | MediaStore/SAF picker routes, identity acting in file apps; bulk work chunked through ByteGovernor; no silent deletion | planned-honest |
| 11 | Login / captcha / fingerprint | Cloud browser, human solves | SecureVault + LoginBrain (owner order, final): masked secure entry, Keystore AES-GCM per-app credentials, optional fingerprint-bound key (system prompt, success/failure only), AI decides field/code/finger by identity, password only into matching package's password field after explicit command. 2 locks unified (owner order): WEB = URL + username/email/number + password (`vault add web example.com`), APP = only app name + drawn pattern (3x3 grid, draw twice to confirm) OR password OR PIN (`vault add app whatsapp`); legacy syntax + entries migrate by derivation; list shows kind+name only; WEB fills only on matching domain, APP only in matching package. Websites too (owner order): `vault add example.com`, domain-normalised entries, fill only when first visible domain (address bar) matches entry domain/subdomain — mismatch or lookalike (example.com.evil.com, examp1e.com) refuses with warning, no visible domain = no fill, real domain in page links does not save phishing. Captcha: pause, user solves, auto-resume — no solving/bypass code. Fingerprint-locked apps: typed PIN/password alternative taken when offered (identity tap + vault fill, exact package, user command, biometric gate if bound) so user is not disturbed for finger; Pattern alternative invented identity way: vault stores dot sequence (masked entry, always fingerprint-bound — finger once authorises vault, agent connects dots per app), dots detected as nodes/virtual nodes and connected via each dot's own accessibility focus/action, one attempt per command verified by unlock delta, failure stops (no retry/lockout). Honest limit: works only where dots expose identity actions with distinguishing identities; single canvas pattern view falls back to PIN/password or finger. No coordinate drawing/dispatchGesture, no device lock-screen pattern/PIN (systemui protected), never banking/protected. OTP asked once, never stored | built |
| 12 | Payments / protected zones | Can click buy buttons | Default-deny banking/wallet/PIN/OTP/payment, before every tier, no model can approve. This is a feature, not a gap | by-design |
| 13 | Permissions setup | No setup | One gate, four allows, re-check on resume, one-line re-enable later. Accessibility + overlay + mic + notifications is the real price of on-device | built |
| 14 | Battery / heat | Cloud burns someone else's power | WorkerMesh lanes + ThermalGuard: hot/low battery sheds background first, judge/action keep running; model loads on demand, freed after | built |
| 15 | Offline | Dead without internet | Core loop offline: semantic classifier, Smart Eye, local judge, graph memory. Cloud is an optional upgrade, never a dependency | built |
| 16 | Urdu / dialect | English-first | Urdu script + Roman Urdu + English meaning matching, ur-PK ASR/TTS, male voice; dialect ASR quality is the honest weak link until own ASR | building |
| 17 | Personal memory | Session memory, cloud profile | Screen Learning graph (version-trusted, reconciling), chat history on device, mistake memory; nothing leaves the phone by default | built |
| 18 | App knowledge / deep links | Knows desktop apps from training | Learned per app+version on this phone; deep-link/intent routes preferred over tapping through; stale version memory purged | building |
| 19 | Error recovery | Cloud model improvises | Postcondition delta verify, replan with alternatives, mistake edges blocked, honest failure reply instead of blind retry | built |
| 20 | Speed | Video stream + cloud round trip | Tier0 exact = milliseconds, machine packets <1.5 KB vs megabytes of video, delta-only, parallel workers, identity action with no finger travel | built |
| 21 | Privacy | Screen video leaves the machine | Screen never leaves as image; packets are structure; cloud only with user's own key and only text the user asked about | built |
| 22 | Cost | Paid subscription | $0 forever-free: open models, on-device compute, optional free-tier keys the user owns | built |
| 23 | Updates / version drift | Retrained centrally | Version mismatch = memory untrusted, purge + relearn; change reconciliation add/remove/update on every visit | built |
| 24 | Canvas / games (no nodes) | Pixels are pixels, works the same | CanvasObjectEngine: segmented objects, fingerprint identity, tracking, synthesized virtual node tree; identity-verified closed loop, coordinates never trusted from memory | building |
| 25 | Background tasks | Runs while you watch | WorkerMesh LOW lane dream/learning, checkpointed workflows resume; Android background limits respected, no fake always-on claims | building |
| 26 | Multi-tasking | One screen, one agent | Priority lanes: judge/action pre-empt perception, learning, dream; thousands of virtual workers over core-bounded threads | built |
| 27 | Coordinate accuracy | Pixel clicking, model-guessed points | Identity acting first (node's own action), logo fingerprint + preview-exact eye check before any fallback, relocate by appearance | built |
| 28 | Small/odd UI elements | Vision model squints | OCR + tree fusion, zoom pyramid into detail, grounding margin -> clarification instead of wrong tap | built |
| 29 | Speaker trust | Anyone at the keyboard | CAM++ voiceprint gate at call start, fail-closed for destructive; enrollment embedding only, no recording stored | built |
| 30 | Halal bounds | None | No music, no living-being imagery, no face recognition, male agent voice — locked in policy, pre-filtered in design | by-design |

## Honest ceilings

- A 256M on-device judge will never out-reason a frontier cloud
  model. Our answer is structure: exact machine formats, hard
  gates, learned screens, and asking instead of guessing.
- Google ASR quality in noise/dialect is the weakest link until an
  own ASR model ships. Speaker verification and clarification
  bound the damage; they do not remove it.
- Android will kill background work when it wants. Checkpoint /
  resume is the honest answer, not fighting the OS.
- Some apps expose almost no accessibility tree and block
  screenshots. Canvas virtual nodes cover much of this; a fully
  protected surface stays protected.
- Captcha solving, fingerprint unlock, payment, and reading a
  one-time code: the user does these. Always. Vault login fill
  happens only on the user's explicit command, in the entry's own
  package, outside protected zones.
