# PluginToolkit CLI (`plugin-toolkit` / `ptk`)

PluginToolkit ships a full headless command-line interface (`plugin-toolkit`, with short alias `ptk`) built on top of the shared `:shared:control` layer (`ToolkitClient`). It provides full parity with the Desktop application for plugins, capabilities, flows, background jobs, repositories, settings, diagnostics, and signing utilities, plus IPC bridges to focus or navigate the running Desktop GUI.

---

## Quick Start & Installation

### 1. Where to Find the CLI
- **Bundled with Desktop Installer**: Located in `app/resources/cli/bin/` (`plugin-toolkit`, `ptk`, `.bat`).
- **Bundled with Portable Zip**: Located in `cli/bin/` inside the extracted `PluginToolkit/` directory.
- **Standalone CLI Archive**: Built via `:apps:cliApp:distZip` / `:apps:cliApp:distTar` (`bin/plugin-toolkit` and `bin/ptk`).
- **From Source (Gradle)**:
  ```powershell
  .\gradlew.bat :apps:cliApp:run --args="--help"
  ```

Bundled Desktop launchers automatically reuse the Desktop App's bundled JRE (no system Java installation required) and automatically detect a `.portable` marker in the app root directory.

### 2. Add `ptk` to Your User `PATH`
```powershell
# Register the CLI bin directory on Windows user PATH
ptk system install-cli

# Preview the PATH registration command without modifying anything
ptk system install-cli --print
```

### 3. Enable Shell Completions
```powershell
# PowerShell
ptk system completions powershell | Out-String | Invoke-Expression

# Bash / Zsh / Fish
ptk system completions bash
ptk system completions zsh
ptk system completions fish
```

---

## Single-Instance Architecture (Hybrid Auto-Attach)

PluginToolkit enforces a single-instance lock (`.lock` + v2 JSON `.lock.info`). The CLI adapts automatically:

1. **Desktop App (or another CLI host) is running**: `ptk` attaches over authenticated loopback JSON-RPC 2.0 (`127.0.0.1:<port>` with constant-time token verification), sharing live jobs, loaded plugins, and caches without lock conflicts.
2. **No host is running**: `ptk` acquires `.lock` as `ownerType=CLI`, boots a minimal scoped Koin runtime matching the command's profile (`MINIMAL`, `PLUGINS_METADATA`, or `FULL_RUNTIME`), and starts a short-lived `LocalJsonRpcServer` so concurrent CLI invocations or a newly opened Desktop App can inspect its status.

Override this behavior at any time with:
- `--attach` — require attaching to an already-running instance (fails with exit code `8` if none is running).
- `--standalone` — force standalone in-process execution.
- `--portable` / `--portable-dir <path>` — run against an isolated portable data directory.

---

## Practical Usage Guide

### Checking Status, Paths & Diagnostics
```powershell
ptk system status
ptk system paths
ptk system doctor
ptk --json system status
```

### Managing Plugins & Plugin Settings
```powershell
# List plugins and inspect a specific package
ptk plugin list
ptk plugin info org.wip.complete --manifest

# Install from a local JAR or configured repository
ptk plugin install .\plugins\completeExample\build\libs\completeExample-2.2.0.jar
ptk plugin install org.wip.complete

# Enable, reload, or run plugin setup
ptk plugin enable org.wip.complete
ptk plugin reload org.wip.complete
ptk plugin setup org.wip.complete

# Configure plugin settings (secrets are masked as ******** by default)
ptk plugin settings list org.wip.complete
ptk plugin settings set org.wip.complete apiKey --env MY_API_KEY
ptk plugin settings get org.wip.complete apiKey --reveal-secrets
```

### Passing Parameters & Running Capabilities / Flows
Parameters can be supplied in multiple ways (later sources override earlier ones):
1. Saved capability/global/flow defaults
2. `--params-file params.json`
3. `--params-json '{"key":"value"}'`
4. `--stdin-params` (reads a JSON object from `stdin`)
5. Repeatable `-p key=value` flags (prefix value with `@path` to load file contents, or pass JSON arrays/objects)

```powershell
# Inspect capability parameters or export Draft 2020-12 JSON Schema
ptk cap list --plugin org.wip.complete
ptk cap info org.wip.complete echo
ptk cap info org.wip.complete echo --schema

# Run synchronously (streams live progress & logs; Ctrl+C cancels by default)
ptk cap run org.wip.complete echo -p message="Hello from CLI"

# Run asynchronously and watch later (Ctrl+C detaches from watch)
$jobId = ptk --quiet cap run org.wip.complete echo -p message="Async run" --async
ptk job watch $jobId

# Keep a synchronous run alive in the host if interrupted
ptk cap run org.wip.complete longTask --detach-on-interrupt

# Pass JSON parameters over stdin and save the output to a file
'{"message":"piped"}' | ptk --json cap run org.wip.complete echo --stdin-params --out result.txt

# Validate, run, export, share, and import flows
ptk flow validate
ptk flow run myFlow -p inputFile=sample.txt
ptk flow export myFlow --out myFlow.zip
ptk flow share myFlow
ptk flow import myFlow.zip --on-conflict rename
```

### Monitoring & Controlling Background Jobs
```powershell
ptk job list --status active
ptk job status <job-id>
ptk job logs <job-id> --follow
ptk job metrics <job-id>
ptk job pause <job-id>
ptk job resume <job-id> --watch
ptk job cancel <job-id>
ptk job report <job-id> --out job-report.txt
```

### Managing Repositories
```powershell
ptk repo add .\build\local-plugin-repo\index.json
ptk repo refresh --all
ptk repo plugins --filter not-installed
ptk repo install-plugin org.wip.minimal
ptk repo conflicts
ptk repo override org.wip.complete https://example.com/repo/index.json
```

### Controlling the Running Desktop GUI via IPC
```powershell
ptk gui status
ptk gui focus
ptk gui open jobs
ptk flow edit myFlow
ptk interactive list
ptk interactive launch org.wip.complete
```

---

## Global Options

| Flag | Description |
| --- | --- |
| `--json` | Emit machine-readable JSON on `stdout` (logs/errors remain on `stderr`). |
| `--ndjson` | Emit streaming newline-delimited JSON events on `stdout`. |
| `-q`, `--quiet` | Emit minimal output (IDs or scalar values only). |
| `-v`, `--verbose` | Enable debug logging on `stderr`. |
| `--no-color` | Disable ANSI styling (also honors `NO_COLOR`). |
| `--non-interactive` | Disable interactive prompts and fail fast on missing input/confirmations. |
| `-y`, `--yes` | Auto-confirm destructive or warning prompts. |
| `--portable` | Enable portable mode in the current working directory. |
| `--portable-dir <path>` | Enable portable mode using the specified base directory. |
| `--safe-mode` | Run standalone with transient default settings. |
| `--attach` | Require attaching to an already-running instance over IPC. |
| `--standalone` | Force standalone in-process execution. |
| `--force-lock` | Clear an unresponsive lock file in standalone mode. |
| `--lock-wait <sec>` | Seconds to wait when another instance lock is releasing (default: `3`). |
| `--timeout <sec>` | Optional command timeout in seconds. |
| `--version` | Print the CLI version and exit. |
| `--generate-completion <shell>` | Generate shell completion script (`bash`, `zsh`, `fish`, `powershell`). |

Root command aliases: `pl` → `plugin`, `capability` → `cap`, `settings` → `config`.

---

## Exit Codes

| Code | Meaning |
| --- | --- |
| `0` | Success |
| `1` | General or unexpected error |
| `2` | Usage or validation error (invalid params, missing `--yes`) |
| `3` | Resource not found |
| `4` | Conflict or instance lock error |
| `5` | Security blocked, unauthorized, or invalid signature |
| `6` | Job execution failed |
| `7` | Job cancelled |
| `8` | IPC or GUI unavailable error |
| `130` | Interrupted (`SIGINT`) |

---

## Command Reference

### `ptk system`
- `ptk system status` — Active instance mode (`ATTACHED`/`STANDALONE`), PID, portable flag, plugins, flows, jobs, memory.
- `ptk system paths` — Canonical app data, settings, plugins, flows, jobs, logs, cache, and scratch disk paths.
- `ptk system logs [--list] [--tail <n>] [--file <name>]` — List or tail log files.
- `ptk system cache status | clean [--yes]` — Inspect or delete cached files.
- `ptk system doctor` — Run diagnostic checks across data directories, plugins, and flows.
- `ptk system update check | install [--force] [--yes]` — Check for and download app updates.
- `ptk system completions <bash|zsh|fish|powershell>` — Print shell completion activation command.
- `ptk system install-cli [--bin-dir <path>] [--print]` — Register the CLI `bin` directory on user PATH.

### `ptk config` (alias: `settings`)
- `ptk config list [<section>]`
- `ptk config get <dot.path>`
- `ptk config set <dot.path> <value>`
- `ptk config reset [<dot.path> | --all] [--yes]`
- `ptk config file-access status | mode <blacklist|whitelist|unrestricted> | add <dir> [--list blacklist|whitelist] | remove <dir> [--list blacklist|whitelist]`
- `ptk config scratch-disks list | add <dir> [--priority <n>] [--disabled] | remove <idOrPath> | test`
- `ptk config startup status | enable [--minimized] | disable`

### `ptk plugin` (alias: `pl`)
- `ptk plugin list [--enabled|--disabled] [--loaded] [--broken] [--updates] [-s <q>]`
- `ptk plugin info <pkg> [--manifest]`
- `ptk plugin install <jarPath|pkg> [--repo <url>] [--folder <dir>] [--async]`
- `ptk plugin uninstall <pkg> [--yes]`
- `ptk plugin update <pkg> [--file <jar>] [--switch-repo <url>]`
- `ptk plugin enable|disable|load|unload|validate <pkg>`
- `ptk plugin reload [<pkg> | --all]`
- `ptk plugin setup <pkg> [--rerun] [--async]`
- `ptk plugin locks [<pkg>] [--refresh]`
- `ptk plugin rescan`
- `ptk plugin changelog <pkg>`
- `ptk plugin actions <pkg>`
- `ptk plugin run-action <pkg> <action> [-p k=v ...] [--params-file <f>] [--params-json <json>]`
- `ptk plugin folders list | add <dir> | remove <dir>`
- `ptk plugin settings list <pkg> [--reveal-secrets] | get <pkg> <key> [--reveal-secrets] | set <pkg> <key> [<val>|--stdin|--env <VAR>] [--no-resume-setup] | clear <pkg> <key> | open-gui <pkg> [--setting <key>]`

### `ptk cap` (alias: `capability`)
- `ptk cap list [--plugin <pkg>] [--context standard|flow|interactive|all] [-s <q>]`
- `ptk cap info <pkg> <capability> [--schema]` (`--schema` emits Draft 2020-12 JSON Schema)
- `ptk cap run <pkg> <capability> [-p k=v ...] [--params-file <f>] [--params-json <json>] [--stdin-params] [--no-save-result] [--async] [--detach-on-interrupt] [--out <file>]`
- `ptk cap defaults list <pkg> [<capability>] | set <pkg> <capability> [-p k=v ...] | set-global <pkg> [-p k=v ...] | clear <pkg> <capability> [<key>]`
- `ptk cap concurrency <pkg> <capability> [<max> | --reset]`

### `ptk flow`
- `ptk flow list [--broken] [--running] [--paused] [-s <q>]`
- `ptk flow info <name> [--schema]`
- `ptk flow run <name> [-p k=v ...] [--params-file <f>] [--params-json <json>] [--stdin-params] [--no-save-result] [--async] [--detach-on-interrupt] [--out <file>]`
- `ptk flow restart <name> [-p k=v ...] [--async]`
- `ptk flow create <name> [--version <v>] [--description <d>]`
- `ptk flow rename <oldName> <newName>`
- `ptk flow delete <name> [--yes]`
- `ptk flow meta <name> --version <v> [--description <d>]`
- `ptk flow concurrency <name> [<max> | --reset]`
- `ptk flow validate [<name>]`
- `ptk flow heal <name>`
- `ptk flow migrate --plugin <pkg>`
- `ptk flow export <name> --out <path.zip|path.json> [--no-subflows]`
- `ptk flow share <name> [--no-subflows]`
- `ptk flow import <pathOrBase64> [--from-base64] [--on-conflict fail|keep|overwrite|rename]`
- `ptk flow defaults list <name> | set <name> [-p k=v ...] | clear <name>`
- `ptk flow edit <name>` (opens in Desktop GUI via IPC)

### `ptk job`
- `ptk job list [--status active|running|queued|paused|ended|all] [--type capability|flow|setup|install|update]`
- `ptk job status <id>`
- `ptk job watch <id> [--no-logs]` (Ctrl+C detaches)
- `ptk job logs <id> [--follow] [--tail <n>] [--level <lvl>]`
- `ptk job metrics <id>`
- `ptk job result <id> [--out <file>]`
- `ptk job report <id> [--out <file>]`
- `ptk job cancel <id> [--force]`
- `ptk job pause|resume|restart <id> [--watch]`
- `ptk job reorder <id> --to <index>`
- `ptk job clear [<id> | --all]`
- `ptk job history [--limit <n>]`
- `ptk job clean-sandboxes`

### `ptk repo`
- `ptk repo list [--type all|remote|local]`
- `ptk repo add <urlOrPath>`
- `ptk repo remove <urlOrName>`
- `ptk repo validate <urlOrPath>`
- `ptk repo refresh [<urlOrName> | --all]`
- `ptk repo plugins [--repo <url>] [-s <q>] [--filter all|installed|updates|not-installed|incompatible]`
- `ptk repo flows [--repo <url>] [-s <q>] [--filter all|installed|not-installed|incompatible]`
- `ptk repo conflicts`
- `ptk repo override <pkg> <repoUrl>`
- `ptk repo install-plugin <pkg> [--repo <url>] [--folder <dir>] [--async]`
- `ptk repo install-flow <flowName> [--repo <url>] [--on-conflict fail|keep|overwrite|rename]`

### `ptk interactive` & `ptk gui`
- `ptk interactive list [--plugin <pkg>]`
- `ptk interactive launch <pkg> [<capability>] [-p k=v ...] [--params-json <json>]`
- `ptk gui status`
- `ptk gui focus`
- `ptk gui open [<screen>] [--plugin <pkg>] [--flow <name>] [--setting <key>]`

### `ptk dev`
- `ptk dev keygen [--out-dir <dir>]` — Generate an RSA-2048 signing key pair.
- `ptk dev verify <jarPath> --public-key <keyOrFile>` — Verify a plugin JAR signature.

---

## Testing the CLI

### 1. Automated Unit & Integration Tests

Run the CLI, control-plane, lock-manager, or full project test suites via Gradle:

```powershell
# CLI command parsing, parameter binding, exit codes, JSON purity, and PATH installer
.\gradlew.bat :apps:cliApp:test --console=plain

# Control-plane JSON-RPC 2.0 loopback round-trip, token auth, streaming events, and Auto-Attach connector
.\gradlew.bat :shared:control:jvmTest --console=plain

# Single-instance AppLockManager v2 metadata & probe tests
.\gradlew.bat :shared:core:jvmTest --console=plain

# Headless execution, transfer, repo, settings, and report services
.\gradlew.bat :shared:logic:jvmTest --console=plain

# Complete multi-module test suite + Kover coverage threshold verification
.\gradlew.bat verifyAll --console=plain
```

### 2. Manual Testing in an Isolated Portable Sandbox

Always pass `--portable-dir` when testing manually so your global user data is untouched:

```powershell
# 1. Build the local example plugin repository (minimalExample + completeExample)
.\gradlew.bat :buildLocalPluginRepo

# 2. Build the installed CLI launchers (bin/plugin-toolkit & bin/ptk)
.\gradlew.bat :apps:cliApp:installDist

# 3. Point a helper variable at the CLI launcher and a fresh sandbox
$ptk = ".\apps\cliApp\build\install\plugin-toolkit\bin\ptk.bat"
$sandbox = ".\build\cli-manual-sandbox"

# 4. Run status, add the local repo, install an example plugin, and execute a capability
& $ptk --portable-dir $sandbox --json system status
& $ptk --portable-dir $sandbox repo add ".\build\local-plugin-repo\index.json"
& $ptk --portable-dir $sandbox repo plugins
& $ptk --portable-dir $sandbox plugin install org.wip.minimal
& $ptk --portable-dir $sandbox cap list --plugin org.wip.minimal
& $ptk --portable-dir $sandbox system doctor
```

### 3. Testing Hybrid Auto-Attach Against the Desktop GUI

Verify live IPC attachment between the Desktop App and CLI without touching global data:

```powershell
# Terminal 1: Start Desktop GUI in the isolated portable sandbox
.\gradlew.bat :apps:desktopApp:runPortable

# Terminal 2: Attach to the running Desktop instance over local JSON-RPC 2.0
$ptk = ".\apps\cliApp\build\install\plugin-toolkit\bin\ptk.bat"
$sandbox = ".\apps\desktopApp\build\portable-sandbox"

& $ptk --portable-dir $sandbox --attach system status
& $ptk --portable-dir $sandbox --attach gui focus
& $ptk --portable-dir $sandbox --attach gui open jobs
& $ptk --portable-dir $sandbox --attach plugin list
```

Expected output from `system status`: `Mode: ATTACHED (DESKTOP)` and `GUI Available: true`.

### 4. Testing Packaged Distributions & Bundled JRE

Verify both the standalone CLI archive and the Desktop portable zip (including bundled JRE fallback and `.portable` auto-detection):

```powershell
# Standalone CLI distribution (contains bin/plugin-toolkit, bin/ptk, and .bat wrappers)
.\gradlew.bat :apps:cliApp:installDist :apps:cliApp:distZip --console=plain
.\apps\cliApp\build\install\plugin-toolkit\bin\ptk.bat --version

# Portable Desktop zip (bundles CLI under PluginToolkit/cli/bin/ using the Desktop JRE)
.\gradlew.bat :apps:desktopApp:packagePortableZip --console=plain
$tmp = Join-Path $env:TEMP "ptk-portable-smoke"
if (Test-Path $tmp) { Remove-Item -Recurse -Force $tmp }
Expand-Archive "apps\desktopApp\build\compose\binaries\main\portable\PluginToolkit-windows-portable-5.0.0.zip" -DestinationPath $tmp -Force

# Verify bundled JRE (with JAVA_HOME cleared) and automatic .portable detection
$oldJavaHome = $env:JAVA_HOME; $env:JAVA_HOME = ""
& "$tmp\PluginToolkit\cli\bin\ptk.bat" --version
& "$tmp\PluginToolkit\cli\bin\ptk.bat" --json system status
$env:JAVA_HOME = $oldJavaHome
Remove-Item -Recurse -Force $tmp
```

### 5. Writing New CLI Unit Tests

`PluginToolkitCli` accepts injectable dependencies so command tests run fast without spawning processes or touching the filesystem:

```kotlin
val out = mutableListOf<String>()
val err = mutableListOf<String>()
val cli = PluginToolkitCli(
    sessionFactory = {
        ConnectedToolkitSession(
            client = mockClient,
            isAttached = true,
            hostPid = 1234L,
            hostOwnerType = LockOwnerType.DESKTOP,
            cleanup = {}
        )
    },
    stdoutWriter = { out.add(it) },
    stderrWriter = { err.add(it) },
    stdinInteractiveProvider = { false }
)
cli.parse(listOf("--json", "system", "status"))
```

Verify in every new test that `--json` commands produce valid JSON on `out` and zero stray log lines on `out`.

---

## Architecture & Future Compatibility

- **`stdout` Purity**: All Kermit logs, SLF4J SimpleLogger output, prompts, and errors are routed strictly to `stderr` so `stdout` stays clean for `--json`, `--ndjson`, pipes, and future MCP `stdio` transport.
- **Control Plane Separation**: `:shared:control` cleanly decouples RPC models, `ToolkitClient`, `InProcessToolkitClient`, `RemoteJsonRpcToolkitClient`, and `LocalJsonRpcServer` from UI/CLI layers, enabling future interactive TUI (e.g., Mosaic) and MCP server frontends without duplicating business logic.
