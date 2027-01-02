# ANGI — Current System State

**Current App Version**: `0.2.12` (build auto from CI run number on main)
**Current branch**: `main` (PR #15 merged; this ledger pushed as a fast-forward docs commit on top of `f6ae2e5`)
**Last Updated**: 2027-01-02

- Post-merge closeout (PR #15): six `daex/audit-*` branches from baseline `17f474a` were integrated on `daex/integration-audit` (tip `29bbfae`), squash-merged to `main` as `f6ae2e528a4c5ba81e5344fbd3f82e34f7f8f00a` ("fix: audit fixes across chat, tools, storage, security and CI (#15)"). Pre-merge CI on `29bbfae`: runs `53356278189` and `53356272560` both green (Build Debug APK success; Publish skipped on PR as expected). Main run `53356804612` on `f6ae2e5`: Build Debug APK success, Publish dev-latest Release success. Published APK: `angi-v0.2.12-build210-debug.apk` (111117659 bytes, sha256 `3ba39a3e42d5d3583cacb20c45f160f6f78fd1ead2d0af0b9bd84fb5666441ff`) at https://github.com/rdave666/angi/releases/tag/dev-latest (target `f6ae2e5`; a later docs-only push supersedes the asset build number with identical app code). Integration/Codex fix chain after the six-way merge (`ba5f2a7`): `7dfdda6` OkHttp `isCanceled()` function call; `a94a66e` SAF dedupe grant refresh + PersistentSandboxShell cancellation finishing under `NonCancellable`; `c2f7bd5` top-level `StreamedToolCallBuilder` + array-parameter `items` schema; `4a0f78c` `: Unit` runBlocking test returns + SAF dedupe test expectation; `e5175e8` `Semaphore(1)` server busy gate + 429 teardown-window polling in test; `29bbfae` here-string greps avoiding SIGPIPE 141 under `pipefail`. Codex re-review on `29bbfae`: no findings, no open threads. All Android verification via GitHub Actions only (no local Gradle). Scope merged: audit-quality (CI retry scoping/permissions/versioning), audit-security (backup exclusions, extractor symlink/caps, bridge token strip, PRoot flags), audit-storage (SAF grant-flag truth, exact revoke, diagnostic cleanup, bounded read), audit-ui (scroll/collectors/unload/tab), audit-tools (cancellation propagation, callId, JSON args, streamed tool calls, server 60s watcher), audit-runtime (busy-claim, stop ordering, resume state carry, orphan results, pinned user text). Still pending: physical S23 tests (keyboard gap measurement, SAF reboot persistence, rootfs install with symlink-parent rejection, IME/stop behaviour); deferred follow-ups: api_server_key storage migration, PRoot /dev//proc//sys bind minimization, parallel/multi tool-call execution loop, Room migration tests, OpenAiHttpServer pre-auth header cap/CORS, real rootfs.tar.xz symlinked-dir listing check before relying on strict symlink-parent rejection.

- Recursive re-audit of merged PR #15 code @ `f6ae2e5` (three parallel read-only sub-agents; lead-verified blocker evidence): BLOCKER — `ConversationService` default scope (:61) has no `SupervisorJob` and send/confirm launches are try/finally with no catch/terminal publish, so one uncaught exception permanently wedges the service busy and later sends still return accepted (draft eaten). Fix prepared on local-only branch `daex/fix-runtime-scope` (worktree `fix-runtime-scope`): supervised scope + catch publishing terminal Failed/Idle + regression tests. MEDIUM — `linux_exec` fresh mode ignores cancellation (`LinuxExecTools.kt:90-97`) and persistent-path `env` quoting always breaks the command (`:123-125`); fix prepared on local-only `daex/fix-linux-exec`. MEDIUM — `OpenAiHttpServer` external forwarding watcher dies at the 60 s socket timeout (:286-294), `forwardExternal` never acquires the `Semaphore(1)` busy gate, and `stop()` abandons in-flight client sockets; fix prepared on local-only `daex/fix-server-external`. MEDIUM-HIGH deferred (needs device-tested PRoot change): bridge tokens passed as env to the PRoot worker (`PhoneBridgeService.kt:76-80`) are readable by guest processes via the host `/proc` bind (`ProotLauncher.kt:93-95`); `bridge.py` strips only child env. Other confirmed follow-ups not yet assigned: confirmation-resume model pinning defeated at engine layer (engines ignore `request.modelId`); orphan gaps around resume/consume cancellation; stop-timeout publishes Idle while a stale job may still write; GenieX generate/load/unload mutex race; clear-history during in-flight generation orphans the run (no FK, saves to deleted conversation id); GenieX string-encoded tool arguments dropped; Models-tab unload gate weaker than Chat gate; SAF `commit()` failure ignored; extractor tolerates truncated archives; CI `find | head` SIGPIPE hazard + publish checkout credentials not disabled. **Push/CI blocked**: GitHub auth missing on this computer (`GITHUB_AUTH_MISSING` / `daex prs` "Bad credentials") — reconnect GitHub in Settings › Integrations › GitHub, then push `daex/ledger-post-15` (`65e4a7e`), push the three fix branches, verify via GitHub Actions, independently review, integrate, and only then merge. Merged audit branches/worktrees (`daex/audit-*`, `daex/integration-audit`) retained until that push succeeds; their content is provably in `main` (`git diff 29bbfae f6ae2e5` empty).

- Fix (this branch `daex/audit-ui`, UI audit): Chat auto-scroll now targets the last item computed from `messages.size` + generating indicator with an `Int.MAX_VALUE` bottom offset and respects `isNearBottom`; `ChatViewModel.initializeChat()` cancels its previous init job before re-init (no duplicate collectors on clear-history); a latched `GenerationState.Failed` no longer blocks model Unload and unload errors render as a dismissible banner cleared on dismiss/new send; the selected tab is `rememberSaveable` with Back returning to Chat. IME mechanism (adjustResize vs imePadding) unchanged pending device measurement. Not device-verified; CI pending.
- Fix (PR #13, merged `adcd233`, build 180): Tools-screen diagnostic Test for SAF tools no longer invents resourceId `angi-diagnostic-test` (always failed "not registered / access denied"); it uses a real granted SAF resource or reports clearly that none is granted yet.
- Fix (this branch, critique follow-ups): SAF diagnostic is now a write→read-back→delete round-trip on a uniquely named file (no orphan test files, no guaranteed FILE_NOT_FOUND); `command` sample args are a harmless `echo`; test console prints tool+arguments for actionable failure reports; the four legacy per-tool flags are no longer consulted (`builtinEnabled` returns true — the migrated opt-out set is the single authority; Linux/Android group switches remain); skill-block budget is trimmed with the ContextManager token estimator instead of a fixed chars conversion; CI caches Robolectric runtime jars (`~/.m2`) and retries `testDebugUnitTest` 3× to absorb Maven Central 429s. The SAF round-trip also checks its write prerequisites up front (a `READ`-only folder or a disabled `android_write_file` now reports an explicit skipped round-trip instead of blaming `android_read_file`). Physical S23 retest on build 180+ still pending — confirm exact failing tool/output before further tool fixes.
- Fix (`daex/audit-runtime`, ConversationService runtime audit): send/confirm/deny/stop now claim state synchronously under a lock with a monotonic generation token (`sendUserMessage` returns acceptance; ChatViewModel should restore the draft on `false`); stop cancels the job before the engine and joins before publishing Idle; confirmation resume carries failures/signatures/reflection count/original user text/engine routing+model ids and validates model/config into a Failed state (with a synthetic tool result) instead of crashing; step-limit, budget-exhaustion, stop-during-confirmation and cancelled-tool-execution orphan tool calls persist synthetic denied results via the normal consume path; memory-recall/skill gating pin the original user text. `CancellationException` from tool execution propagates in ConversationService (depends on the ToolExecutor `runCatching` fix owned by another agent). New `ConversationServiceTest` (6 tests, CI-only — no local Gradle run). Physical S23 verification still pending.

## Capability & tool registry + custom skills (this branch, not device-verified)

- `ToolRegistry` is now thread-safe, sorted-snapshot and origin-aware (`BUILTIN`/`CUSTOM`/`SKILL`, skill-owner guarded); custom/skill tools cannot shadow built-ins and a live `toolsFlow` drives the Tools screen.
- Capability policy uses the registered origin/definition (bound in `AngiApp`): any valid custom tool name works (the old `custom_` prefix gate silently disabled e.g. `weather_lookup`), per-tool toggles persist as opt-outs instead of flipping whole groups, and tools whose definition demands confirmation always prompt.
- Custom skills: `SkillSpec`/`SkillValidator`/`SkillRepository`/`SkillCatalog` — JSON import (`{"skills":[...]}`) or dropped-in `filesDir/skills/<id>/SKILL.md` (+ optional `tools.json`); instructions enter the system prompt keyword/`alwaysActive`-gated with size bounds, bundled tools register as `SKILL`-origin through the same validation/host-allowlist/policy path. Bundled example: `github_repo_explorer` (seeded from assets on first run).
- Settings exposes a skills master switch plus per-skill import/export/enable/delete; corrupt manifests now report errors instead of silently dropping entries.
- Verified locally: full `:app:testDebugUnitTest` green and `:app:assembleDebug` succeeded (APK contains `assets/skills/github_repo_explorer/`). GitHub `build-apk.yml` (tests + lint + APK artifact) is the release check for this PR; physical S23 verification still pending.


## Build 26 (in progress) — Kali rootfs image selection fix

- Fixed Kali initial install failing with "apt command can't be found": `LinuxDistroCatalog.selectImageUrl` now filters by LXC product name (`kali`/`debian`), not just release/arch. The old code could pick Arch/Void `current` arm64 images (newer timestamp) instead of Kali.

## Build 25 — Startup crash fix

- Fixed startup crash (Room schema validation): `MemoryEntity` now declares `index_memories_key`/`index_memories_updatedAt`; added idempotent `MIGRATION_2_3` and registered it.

## Build 24 — Safe-drawing inset fix + branch/release cleanup

- Applied safe-drawing inset fix (`WindowInsets.safeDrawing`) so content clears the status bar.
- Stale remote branches deleted; `main` is the only branch.

## Build 23 — Autonomous agent core, persistent memory, extensible tools, rootless Kali

- **Objective/plan loop**: `ConversationService` now runs objective → plan → tool → observation → adaptation with bounded reflection, explicit `ExecutionEvidence`, truthful `VERIFIED`/`UNVERIFIED` outcomes and failure recovery guidance. `GenerationState.AwaitingConfirmation` now resumes via `confirmPendingTool()` / `denyPendingTool()` instead of stalling.
- **Memory & context**: Room `memories` table with non-destructive `MIGRATION_1_2` (preserves conversations/models); `MemoryService` extracts and recalls durable facts/preferences/objectives/lessons; `ContextManager` compacts long tool output and windows history to a configurable token budget while protecting recent turns and tool failures.
- **Tools & permissions**: 10 real Android system tools (battery, connectivity, clipboard, notification, settings, app launch/list, TTS, toast) plus persisted custom HTTP/shell tool manifests with host allowlists, strict placeholder escaping and no redirects. Sensitive actions require explicit approval in Chat.
- **Rootless Kali**: selectable Kali Linux rolling ARM64 in the same canonical `filesDir/linux-sandbox` PRoot tree (no second runtime, no root), with consent-gated authorised security toolkit installation (`KaliAuthorizationPolicy`, 365-day expiry).
- **Local/remote parity**: Chat input state now follows the selected local or external inference source; GenieX emits each tool request once per generation.
- **Verification**: new JUnit4/Robolectric suites for agent core, memory, context, custom/Android tools, Kali spec/authorization and capability policy. CI (Build Android APK workflow) is green; the debug APK artifact is uploaded. Physical S23 acceptance still pending. Do not mark device-verified until run on hardware.

## Build 22 — Rootfs persistence + GLM base URL repair

- Code defect confirmed: `LinuxInstaller.installDebian()` previously deleted the live rootfs at the beginning of each install and again on any failure. This destroyed packages, configuration and home files even if network download failed.
- Fixed: live Debian is never deleted by an installation attempt; install is staged separately, smoke-tested and then activated, with an installation-wide mutex and preserved /workspace.
- Fixed: missing-marker recovery for completed Debian roots, atomic marker write, no automatic creation of an empty rootfs by `ensureLayout`, safer Diagnostics buttons and confirmation before explicit rootfs deletion.
- Fixed: external provider `/api/paas/v4` was incorrectly rewritten to `/api/paas/v4/v1` both by Android external chat and its local gateway. Shared normalizer preserves versioned URLs.
- Fixed: Console command output could trail the command-completion sentinel on stderr and surface under the next command. Completion marker now follows stdout, and Console respects Android status-bar padding.
- Device tests **not yet performed**: S23 upgrade persistence, GLM chat, real PTY, Codex and outbound phone bridge. Files erased by prior versions or app uninstall are not recoverable.
- CI release: pending. Do not mark verified until the exact branch build is green and main APK is published.

## Current engineering status (supersedes historical verification claims below)
- **0.2.9 build 21 (development):** Android-selected local/remote model gateway, external Chat Completions SSE/tool passthrough, external Responses passthrough, and private Debian bootstrap file.
- **Physical S23 test: NOT VERIFIED.** Unit tests and CI passing do not prove device functionality.
- **Known device failures reported:** persistent Debian Console is not working; outbound phone bridge is not working; compact Console header needs correction.
- **Codex:** neither CLI installation nor authentication is verified; local GenieX does not implement Responses.
- No Android provider credentials are copied to Debian; it receives only a loopback-scoped gateway key.
- No PRoot/rootfs replacement or permission removal.

---

## Verified Working Items

1. **Model Import & Load Path Isolation (`LocalModelRepository` & `GenieXInferenceEngine`)**:
   - `importModelFromUri()` copies, validates, and registers models into Room with `AVAILABLE` state without activating them.
   - Removed `setActiveModel()` from import flow and preset initialization.
   - Default imported GGUF preferred compute to `CPU` for initial verification and stability.
   - User-selectable compute units: `CPU`, `GPU`, `NPU`, `HYBRID` exposed in `ModelCard` via interactive chips prior to loading.
   - Completely removed `determineTotalModelLayers()` and all layer count heuristics.
   - Minimal `ModelConfig` passed to GenieX:
     - CPU: `nGpuLayers = 0`, `compute_unit = "cpu"`, `nCtx = model.contextLength`
     - GPU: `nGpuLayers = -1`, `compute_unit = "gpu"`, `nCtx = model.contextLength`
     - HYBRID: `nGpuLayers = -1`, `compute_unit = "hybrid"`, `nCtx = model.contextLength`
     - NPU: `nGpuLayers = -1`, `compute_unit = "npu"`, `nCtx = model.contextLength`
   - Explicit lifecycle state progression: `AVAILABLE` -> `LOADING` -> `LOADED` or `FAILED`.
   - Native load success (`LlmWrapper.build()`) is the only trigger that updates `activeModel` and marks state `LOADED`.
   - On load failure: state becomes `FAILED`, active model remains unchanged, model file is preserved on disk, and comprehensive error details are displayed.
   - Diagnostics logged before `LlmWrapper.build()`: model path, existence, byte size, GGUF magic, runtime ID, compute unit, nCtx, nGpuLayers, SoC / device ABI, and GenieX SDK initialization state.
   - [VERIFIED]

2. **Physical S23 Device Model Verification**:
   - Qwen 0.6B GGUF imported, loaded on CPU, and generated streaming tokens natively on physical Samsung Galaxy S23 Ultra (SM-S918B).
   - [VERIFIED]

3. **Debian Rootfs Extraction & Symlink Security (`SecureArchiveExtractor`)**:
   - Guest-absolute TAR symlinks (e.g. `/etc/alternatives/pager`) treated as paths inside rootfs and rewritten to relative links (`../../etc/alternatives/pager`) preventing Android host `/` leakage.
   - Lexical normalized containment checks without following already-created guest links (eliminated `canonicalFile` pitfalls).
   - Preserves TAR executable mode bits parsed from header mode field offset 100.
   - Supports USTAR prefix field offset 345 and GNU long pathname/linkname entries.
   - Safe hardlinks with relative fallbacks that never contain host absolute paths.
   - Debian `/etc/resolv.conf` replaced using NOFOLLOW deletion semantics (`DebianDistroSpec.writeResolvConf`) before writing regular DNS resolver file.
   - All 8 test scenarios verified in unit test suite.
   - [VERIFIED]

4. **Unified Linux Ownership & Single Storage Tree**:
   - `LinuxSandboxManager` is the single PRoot/Debian environment manager.
   - Single storage tree strictly at `filesDir/linux-sandbox/` (`rootfs/`, `workspace/`, `tmp/`).
   - Removed runtime usage and fallback routing of `DefaultLinuxEnvironmentManager` in `AngiApp`, `DiagnosticsViewModel`, and tool pipelines.
   - [VERIFIED]

5. **Filesystem Convergence**:
   - `linux_exec("echo hello > /workspace/test.txt")` and `linux_read_file("/workspace/test.txt")` address the identical physical file (`paths.workspaceDir`).
   - Tested and verified via regression tests.
   - [VERIFIED]

6. **Per-Conversation Shell State**:
   - Removed `"default_conversation"`.
   - Real `conversationId` propagated via `ToolExecutionContext` from `ConversationService` through `ToolExecutor` into `LinuxExecTool` and `sandboxManager.shellFor(conversationId)`.
   - Context is not exposed as a model-callable parameter.
   - [VERIFIED]

7. **Install Metadata & Checksum Integrity**:
   - SHA-256 computed over actual downloaded archive bytes via `MessageDigest` during streaming download.
   - Real checksum stored in metadata; `expectedSha256` explicitly set to `"NOT VERIFIED"` for rolling LXC images unless statically pinned.
   - Fake checksum strings eliminated.
   - [VERIFIED]

8. **Diagnostics Integration & Progress Verification**:
   - `DiagnosticsViewModel` bound directly to `LinuxSandboxManager` for lifecycle (download, install, delete, R/W self-test).
   - `DiagnosticsScreen` updated to render reactive install progress state, granular step badges, and status color mapping.
   - `LinuxInstallProgressTest` comprehensive Robolectric test suite (5 tests covering step sequence, progress event streaming, failure isolation, and ViewModel state transitions) all verified passing.
   - [VERIFIED]

9. **Versioned Builds & Strict CI Release Automation**:
   - Gradle `app/build.gradle.kts` single source of truth: `versionName = "0.2.6"`, `versionCode = 18`. No hard-coded fallbacks in CI.
   - Dynamic version display from `BuildConfig` in `SettingsScreen` and `DiagnosticsScreen` under App Version & Build.
   - Subtle monospace footer (`ANGI v0.2.6 (build 18)`) rendered across Settings and Diagnostics screens.
   - CI workflow (`.github/workflows/build-apk.yml`) extracts Gradle `versionName`/`versionCode` dynamically, creates `angi-v0.2.6-build18-debug.apk`, force-updates `dev-latest` tag to current `${GITHUB_SHA}`, and updates `ANGI Development Build` release asset on `dev-latest`.
   - [VERIFIED]

10. **Model Unload Control & State Consistency**:
    - `InferenceEngine.unloadModel()` closes native `LlmWrapper`, clears active LLM and model references, resets runtime state to READY, and preserves imported files on disk. Guarded against unload during active generation across runtime engines.
    - Replacement model load clears persisted active model ID prior to build attempt, ensuring failed loads leave active model state cleanly reset to `null` rather than referencing stale un-loaded models.
    - `ChatScreen` top bar displays explicit `Unload` button near compute badge when model is active, showing `No model loaded` and disabling text input/send after unload.
    - `ModelManagerScreen` displays `Unload Model` button on active model card (replacing `Load Model`).
    - Covered by `ModelUnloadLifecycleTest` Robolectric suite (8 unit tests verifying native cleanup, replacement state clearing, generation unload guard, YAML workflow rules, disk persistence, and chat input disablement).
    - [VERIFIED]

11. **OpenAI-Compatible Local HTTP API (`OpenAiApiService` & `OpenAiHttpServer`)**:
    - Embedded Android foreground service (`OpenAiApiService`) running `OpenAiHttpServer`.
    - Routes all requests directly through existing `InferenceEngine` (no separate model loading or second runtime).
    - Default bind: `127.0.0.1:8080`. Optional LAN mode binds `0.0.0.0` internally and requires Bearer token authentication.
    - **LAN Endpoint Display Fixes**:
      - Client endpoint never shows or copies `0.0.0.0`.
      - Detects local Wi-Fi/LAN IPv4 via `NetworkUtils.getLocalIpv4Address()` and renders `http://<PHONE_LAN_IP>:<PORT>/v1`.
      - If no LAN address is available, displays `"LAN address unavailable"` and disables copy.
      - Device-only mode displays `http://127.0.0.1:<PORT>/v1`.
    - **State Reconciliation Fixes**:
      - Persisted `isApiServerEnabled` starts service on app/process initialization (`AngiApp.onCreate()`).
      - Start failures truthfully update runtime state to stopped and reconcile persisted setting to `false`.
      - Switch in `SettingsScreen` represents actual running state.
    - **Disconnect Cancellation & Concurrency**:
      - Full disconnect cancellation implemented for both streaming (SSE) and non-streaming requests.
      - Parallel socket disconnect watcher detects TCP FIN/RST or connection close, cancels request job, invokes `inferenceEngine.cancel()`, and releases `inferenceLock`.
      - Inference lock reliably released; subsequent requests are never blocked with 429 after client disconnect.
    - **Exact Byte Content-Length Body Parsing**:
      - Reads exact `Content-Length` byte count from stream before UTF-8 decoding, cleanly supporting non-ASCII / multi-byte characters.
    - **Model Field Behavior**:
      - Accepts active model ID and stable alias `angi-loaded-model`.
      - Rejects invalid/unloaded model IDs with HTTP 400 (`invalid_request_error`).
      - `/v1/models` exposes the active model ID and `angi-loaded-model` alias (or empty array if no model is loaded).
    - **Automated Test Suite (`OpenAiApiServerTest`)**:
      - 14 tests covering `/health`, `/v1/models`, dynamic model change without restart, LAN 0.0.0.0 internal bind, client endpoint never exposing 0.0.0.0, LAN detected IP vs unavailable, non-streaming & streaming chat, Bearer auth, 503 no-model, 429 busy rate limit, streaming disconnect cancel, non-streaming disconnect cancel, inference lock release, UTF-8 byte Content-Length parsing, active model ID & alias acceptance, wrong model 400 rejection, and service restart reconciliation.
    - [VERIFIED IN UNIT TESTS]

12. **Local Test Suite & Build Compilation**:
    - All unit tests passing (`:app:testDebugUnitTest`), including `OpenAiApiServerTest` and `ModelUnloadLifecycleTest`.
    - Gradle compilation successful (`compile_applet`).
    - Lint check passed (`:app:lintDebug`).
    - [VERIFIED]

13. **Outbound Phone Bridge (v0.2.2 / build 14)**:
    - APK bundles the standard-library Python worker from `connectors/phone_bridge/bridge.py` through the Android generated-assets API.
    - Settings → Remote Phone Bridge stores relay HTTPS URL and a private worker token, with explicit shell/Codex opt-ins and Connect/Disconnect/Forget controls.
    - User-started foreground service runs the worker through the existing `LinuxSandboxManager`/PRoot Debian installation. No inbound phone port or second rootfs; no silent reboot/app auto-start.
    - Authenticated relay, CLI and stdio MCP tools queue status/API/shell/Codex jobs and retrieve results. Separate worker/controller tokens; redirect rejection, bounded output/timeouts, durable result delivery and no automatic replay of uncertain executions.
    - API forwarding supports health, model listing and non-streaming chat. Codex starts independent `codex exec` tasks using local authentication and its workspace-write sandbox; it must already be installed in ANGI's Debian environment.
    - Worker preferences and result state are excluded from Android backup/device transfer. Relay deployment, S23 pairing, Android service lifecycle and real on-device Codex execution remain NOT VERIFIED.
    - Python integration tests: 21 passed. Android unit tests, lint and debug APK build passed in the cloud. Bundled worker bytes match the tested source; physical device acceptance remains pending.
    - Setup: `connectors/phone_bridge/README.md`. HTTPS relay hosting is provider-independent; Cloudflare Tunnel/ngrok are optional alternatives.

14. **External OpenAI-Compatible Model Provider (v0.2.2 / build 14)**:
    - Settings adds Local / External inference source selection while preserving the loaded local GenieX runtime.
    - External provider accepts an OpenAI-compatible base URL and API key, normalizes optional `/v1`, fetches `GET /v1/models`, and persists selected model ID.
    - External chat uses `POST /v1/chat/completions` with SSE streaming and request cancellation.
    - Standard OpenAI function/tool calls are translated into the existing ANGI `ToolRegistry` / `ToolExecutor` loop.
    - Existing Debian/PRoot tools are reused; `linux_write_file` writes into the same `/workspace` storage tree used by local models and the phone bridge.
    - Tool result messages preserve the provider's `tool_call_id` across follow-up turns.
    - External API key is stored in a dedicated private preferences file excluded from cloud backup and device transfer.
    - URL normalization and `/v1/models` parsing tests added. Physical endpoint/tool-call acceptance remains pending.

15. **Stable Development APK Signing (v0.2.3 / build 15)**:
    - CI no longer creates a fresh random debug keystore on each ephemeral runner.
    - Development APKs use the fixed AOSP Android 14 test signing identity pinned to `android-14.0.0_r1`.
    - Source key/certificate downloads are SHA-256 pinned before conversion into the temporary CI keystore.
    - CI verifies the keystore certificate fingerprint before compilation and verifies the final APK signer after compilation.
    - Builds 15+ can update one another in place without uninstalling ANGI or deleting its app data.
    - One unavoidable transition remains: builds 14 and earlier used random CI signatures, so the first move to build 15 requires one final uninstall/reinstall.
    - The AOSP test key is development-only and must never be used for a production/Play release.

16. **In-App Debian Command Console (v0.2.4 / build 16)**:
    - New top-level Console tab uses the existing `LinuxSandboxManager` / persistent PRoot shell directly; no model, relay or VPS dependency.
    - Default console cwd is `/workspace`, shared with ANGI Linux tools and the phone bridge.
    - `PersistentSandboxShell.run()` now supports a live output observer for stdout/stderr while preserving existing buffered tool results.
    - Console renders streaming stdout/stderr, persistent cwd, completion/exit status and bounded scrollback.
    - While a process is running, the same input field sends stdin directly to that foreground process for interactive/device-auth workflows.
    - Stop sends the existing foreground cancellation path; Reset Shell destroys the console shell and returns the next session to `/workspace`.
    - Console layout uses IME padding so the command field remains accessible above the Android keyboard.
    - Interactive input is not mirrored into ANGI console scrollback.
    - Physical S23 interactive/login acceptance remains pending.

17. **Codex Local-Bin PATH Integration (v0.2.5 / build 17)**:
    - Debian/PRoot default PATH now includes `/root/.local/bin`.
    - Official Codex installs under `$HOME/.local/bin`, so new Console shells can invoke `codex` directly without a manual `export PATH=...`.
    - Phone bridge workers launched through the same PRoot environment inherit the same PATH, allowing `shutil.which("codex")` and Codex task execution to detect the installed CLI after reconnect.
    - Existing running shells/workers must be reset/restarted once to inherit the new environment.

18. **Pseudo-Terminal Console Mode (v0.2.6 / build 18)**:
    - Console defaults to TTY mode and launches normal commands through Debian `script -qefc ... /dev/null`, giving interactive CLIs a pseudo-terminal.
    - Fixes Codex `exec` waiting indefinitely on `Reading additional input from stdin...` when the Console's persistent shell is backed by Android pipes.
    - Stateful shell builtins such as `cd`, `export`, `unset`, aliases, `source`, and `umask` bypass the TTY wrapper so persistent shell state remains intact.
    - UI exposes a TTY mode ON/OFF control for commands that explicitly need pipe semantics.
    - New Debian installs include `util-linux` so the `script` PTY helper is available by default; existing installs receive a targeted install hint if it is missing.
    - Physical S23 Codex exec acceptance remains pending.

19. **Compact terminal-first UI (v0.2.7 / build 19)**:
    - Terminal occupies remaining flexible height; status is a single header row.
    - TTY toggles through a small status indicator, with Clear/Reset/Help in overflow menu.
    - Keyboard Send submits command and retracts keyboard automatically.
    - Compact Run/Stop icons remain next to command input.
    - Physical keyboard and device acceptance pending.

20. **Frosted Slate Console styling (v0.2.8 / build 20)**:
    - Scoped Compose palette follows the approved ANGI Terminal First — Frosted Slate design: soft slate surfaces, muted blue and mint accents, thin translucent borders and shallow elevation.
    - Preserves the terminal-first layout, keyboard dismissal on Send, console actions, TTY mode, output scrolling and readable monochrome terminal output.
    - The Console only receives these changes; global navigation and unrelated tabs retain the existing ANGI theme.
    - Avoids costly backdrop blur over frequently updating console content.
    - Physical S23 rendering, performance and keyboard checks remain pending.

---

## Unresolved Defects

- Persistent Debian Console: nonfunctional on S23 (reported); root cause and physical retest pending.
- Outbound HTTPS phone bridge: nonfunctional on S23 (reported); relay/device acceptance pending.
- Compact Console status header: user reports needs fixing.
- Codex installation/authentication and interactive PTY: not completed.

---

## CI & Build State

- **App Version**: `v0.2.12` (versionCode = CI run number on main; local Gradle fallback `26`)
- **Latest merged PR**: #15, squash merge `f6ae2e528a4c5ba81e5344fbd3f82e34f7f8f00a` on `main` (parent `17f474a`); pre-merge integration tip `29bbfae`.
- **Main-branch CI / release**: run `53356804612` on `f6ae2e5` — Build Debug APK success, Publish dev-latest Release success. Published asset `angi-v0.2.12-build210-debug.apk`, sha256 `3ba39a3e42d5d3583cacb20c45f160f6f78fd1ead2d0af0b9bd84fb5666441ff`, target commit `f6ae2e5`, https://github.com/rdave666/angi/releases/tag/dev-latest . This docs-only ledger commit on `main` triggers a fresh main run whose publish step supersedes the asset with the next build number (identical app code).
- **Physical Samsung S23 acceptance**: NOT VERIFIED for Debian gateway, Console, phone bridge or Codex.

---

## Physical S23 Acceptance State

- PRoot native binaries (`libproot.so`, `libtalloc.so.2`) aligned for ARM64-v8a.
- Qwen 0.6B CPU execution VERIFIED on Samsung Galaxy S23 Ultra (SM-S918B).
- Model Load Acceptance Progression for Snapdragon 8 Gen 2:
  1. CPU: VERIFIED (Qwen 0.6B loaded and generated tokens).
  2. GPU: Pending next device execution run.
  3. HYBRID: Pending next device execution run.
  4. NPU: Pending Qualcomm QNN / GenieX NPU execution run.
- OpenAI-Compatible API Physical S23 Acceptance (Marked NOT VERIFIED until manual S23 test):
  1. Real loaded GenieX model exposed through `/v1/models`: NOT VERIFIED
  2. Real `/v1/chat/completions`: NOT VERIFIED
  3. Real SSE token streaming: NOT VERIFIED
  4. Connection from another Android app using OpenAI `base_url`: NOT VERIFIED
  5. LAN connection from another device: NOT VERIFIED
  6. Cancellation of real GenieX generation on disconnect: NOT VERIFIED


