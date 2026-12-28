[![Build Android APK](https://github.com/rdave666/angi/actions/workflows/build-apk.yml/badge.svg?event=push)](https://github.com/rdave666/angi/actions/workflows/build-apk.yml)

# ANGI

**Current version: 0.2.11 (build 23)**

## Autonomous agent core, memory, extensible tools and rootless Kali (0.2.11)

- **Objective-driven execution:** ANGI builds an inspectable plan for each objective, independently selects and executes real tools, observes results, adapts on failure with bounded retries/reflection, and reports a `VERIFIED` or `UNVERIFIED` outcome backed by real successful tool evidence. Tool calls that cross a permission boundary pause for explicit **Approve / Deny** in Chat and resume from the exact pending state.
- **Persistent memory & dynamic context:** Facts, preferences, objectives and lessons are stored in Room and survive restarts (non-destructive database migration). `ContextManager` compacts long tool outputs, injects recalled memories and the active plan, and keeps recent messages and failures inside a configurable token budget.
- **Extensible tools:** Settings → *Autonomous Memory & Context* imports/exports custom tool manifests (host-allowlisted HTTP or escaped PRoot shell templates, no credentials in manifests) and toggles 10 real Android system tools (battery, connectivity, clipboard, notifications, settings, app launch/list, TTS, toast). Privacy/side-effect tools always require confirmation.
- **Rootless Kali Linux:** Choose Debian 12 or Kali Rolling in Settings; both populate the single canonical `filesDir/linux-sandbox` PRoot tree with mandatory `--link2symlink` and `-L`. Kali security tooling (`nmap`, `tcpdump`, `dnsutils`, `hashcat`, `john`, `kali-tools-top10`, etc.) is excluded from the base image and installed only after explicit authorised-use consent with a nonblank scope and 365-day expiry. Everything remains rootless PRoot; no Android root is requested.
- **Optional remote providers:** Local GenieX remains the default and works offline; external OpenAI-compatible providers remain optional and now share the same autonomous loop, memory and tool policy.

Physical Samsung Galaxy S23 Ultra acceptance for the new installer/toolkit flows remains required.

## Debian persistence and external v4 provider fix (0.2.10)

- **Non-destructive installs.** Existing Debian installations survive duplicate Install actions. Fresh installations use a separate staging directory, and are activated only after PRoot and package checks succeed. Failed attempts clean staging only, never the installed Debian filesystem or shared `/workspace`.
- **Marker recovery.** When an old installation has lost its single `install` marker but retains Debian release metadata, bash, Python and dpkg files, ANGI detects it as installed without downloading again.
- **Safer Diagnostics.** The destructive Reinstall shortcut is replaced by Refresh; Delete now requires confirmation. Deletion removes the Debian rootfs, /root and installed agent state, not the separately mounted /workspace.
- **GLM-compatible external URLs.** Base URLs with versioned paths such as `https://open.bigmodel.cn/api/paas/v4` are not changed to `/v4/v1`. Android external chat and the Debian gateway use the same URL normalizer.
- **Console stability.** Command-completion markers now travel on stdout, preventing stale stdout from appearing under the next command; status-bar padding keeps system icons clear of the Console header.

**Physical-device acceptance remains necessary.** Files already removed by an older build's destructive reinstall, by uninstalling the APK or by clearing Android app data cannot be recovered by this update. Stable development signing, internet permissions, existing model imports and the shared PRoot layout are preserved.



## Use the ANGI-selected model from Debian (0.2.9)

No model weights, external provider key or second runtime are installed inside Debian.
The embedded OpenAI-compatible HTTP gateway now follows **Settings → Model Source** on every request.
Select **Local** to use the loaded GenieX model or **External** to use your configured
OpenAI-compatible model and key. Enable **Settings → OpenAI-Compatible API**.

ANGI writes a private, scoped bootstrap file inside the *existing* Debian installation
when the API server starts (or when Debian is installed afterwards).
Inside Debian:

```sh
. /root/.config/angi/model-gateway.sh
curl -sS -H "Authorization: Bearer $OPENAI_API_KEY" \
  -H "Content-Type: application/json" \
  -d '{"model":"angi-active-model","messages":[{"role":"user","content":"Hello from Debian"}]}' \
  "$OPENAI_BASE_URL/chat/completions"
```

`OPENAI_BASE_URL` is Android's loopback API (`http://127.0.0.1:8080/v1` by default);
`ANGI_MODEL` is `angi-active-model`. This shell file stores only a **separate
loopback-only gateway key**, never the upstream model provider's credential.
Other Android apps cannot call the API anonymously. The bootstrap file is removed
when ANGI's local API stops, and recreated on restart. Existing shells need to source it explicitly.

For external models, the gateway transparently forwards chat-completion payloads, tools,
tool results and SSE chunks. `POST /v1/responses` forwards **only when the configured
external provider actually supports Responses**. Local GenieX currently supports
Chat Completions, not the Responses API, so local Codex compatibility is still unfinished.
This feature does **not** install Codex/OpenCode, repair the interactive terminal PTY,
or establish the outbound phone bridge; those require separate device acceptance.

ANGI is an Android AI assistant built around local Qualcomm GenieX inference, an isolated Debian/PRoot workspace, tool execution, an OpenAI-compatible local API, and an outbound phone bridge.

## Local + external models

ANGI can now keep the local GenieX model available while optionally routing chat to an external OpenAI-compatible provider.

In **Settings → Model Source**:

- choose **Local** to use the loaded on-device GenieX model;
- choose **External** to use an OpenAI-compatible endpoint;
- enter the provider base URL (with or without `/v1`) and API key;
- tap **Load models** to fetch `GET /v1/models`;
- select a model from the returned list.

External chat uses `POST /v1/chat/completions` with streaming support. When the provider supports OpenAI function/tool calling, ANGI exposes its enabled tool registry to that model. This includes the existing Debian tools such as `linux_read_file`, `linux_write_file`, `linux_list_directory`, and `linux_exec`. File writes resolve into the same Debian/PRoot `/workspace` used by local models and the phone bridge.

The external API key is stored separately from general settings and excluded from Android backup/device transfer.

## Phone bridge

ANGI includes an outbound phone bridge for remote diagnostics, Debian commands and optional Codex tasks. Configure it in **Settings → Remote Phone Bridge**.

[Relay, pairing and MCP setup](connectors/phone_bridge/README.md).


## Development APK upgrades

Starting with **0.2.3 / build 15**, CI uses one fixed development signing identity instead of generating a new random debug key on every GitHub Actions runner. Builds 15+ therefore install as normal Android updates over one another and preserve ANGI app data, model metadata, settings and the Debian/PRoot installation.

**One-time transition:** builds 14 and earlier were signed with ephemeral CI keys. Android cannot update an installed APK to a differently signed APK, so moving from any pre-15 build to build 15 requires one final uninstall/reinstall. After build 15 is installed, later development APKs should update in place.

The fixed signing identity is the public AOSP test key and is for development builds only. It must never be used for a production/Play release.


## In-app Debian console

ANGI 0.2.4 / build 16 adds a **Console** tab that talks directly to the existing Debian/PRoot shell. It does not require a model, the phone bridge, or the VPS.

The console:
- starts in the shared Debian `/workspace`;
- runs normal shell commands through the existing persistent PRoot shell;
- streams stdout and stderr into the app while the command is running;
- keeps shell state such as current directory and exported environment variables between commands;
- supports interactive stdin while a process is running;
- provides Stop, Clear Output, and Reset Shell controls;
- keeps the command field above the Android keyboard with IME-aware layout.

This is intended for workflows such as CLI/device authentication where a browser login URL or code must be visible directly on the phone. Example: `codex login --device-auth` after Codex is installed inside ANGI's Debian environment.

Interactive input sent to a running process is not duplicated into ANGI's console output, reducing accidental on-screen exposure of passwords or tokens.


## Codex PATH integration

ANGI 0.2.5 / build 17 adds `/root/.local/bin` to the default Debian/PRoot `PATH`. The official Codex installer places the CLI there, so new ANGI console sessions and the phone bridge can find `codex` directly without manually exporting PATH each time.

After installing Codex, use **Reset Shell** in the Console (or restart the phone bridge) so the new process environment is picked up.


## Pseudo-terminal console mode

ANGI 0.2.6 / build 18 adds a real **TTY mode** to the in-app Debian Console. When enabled (the default), commands are launched through Debian's `script` pseudo-terminal helper so interactive CLIs see a terminal instead of an open pipe.

This fixes tools such as Codex hanging on messages like `Reading additional input from stdin...`. Shell-state commands such as `cd` and `export` still execute directly in the persistent shell so working directory and environment changes survive between commands.

Fresh Debian installs include `util-linux` (which provides `script`). Existing installations that do not already have it can run `apt update && apt install -y util-linux` once.


## Compact console UI (0.2.7)

The console prioritizes the scrollable live terminal viewport: a one-row header shows cwd, Debian readiness and tappable TTY status. Clear, Reset and short help move to the overflow menu. The command line has a context-sensitive Run/Stop icon, and the keyboard Send action submits the command and hides the keyboard to expose output. The input stays accessible above the soft keyboard.


## Frosted Slate Console theme (0.2.8)

The Debian Console now uses **ANGI Terminal First — Frosted Slate**, a restrained glass-inspired styling treatment with layered translucent blue-slate surfaces, subtle borders and soft depth. Glacier-blue actions, mint readiness/TTY indicators, and accessible off-white monospace terminal output replace the previous high-contrast cyan-on-black treatment.

The styling is scoped to the Console so the existing ANGI navigation and other screens remain unchanged. No expensive live backdrop blur is applied over terminal text. The compact one-line status toolbar, expandable live terminal, keyboard-aware command input, TTY toggle and overflow maintenance menu are preserved.
