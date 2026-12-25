# PluginToolkit CLI (`plugin-toolkit` / `ptk`)

PluginToolkit ships a full headless command-line interface (`plugin-toolkit`, with short alias `ptk`) built on top of the shared `:shared:control` layer (`ToolkitClient`). It provides full parity with the Desktop application for plugins, capabilities, flows, background jobs, repositories, settings, diagnostics, and signing utilities, plus IPC bridges to focus or navigate the running Desktop GUI.

## Installation & Bundling

- **Bundled with Desktop App**: Every Desktop installer includes the CLI under `app/resources/cli/bin/` (`plugin-toolkit`, `ptk`, `.bat`), and every portable zip includes it under `cli/bin/`. The bundled launcher scripts automatically reuse the Desktop App's bundled JRE and inherit the `.portable` marker when present.
- **Standalone CLI Archive**: `:apps:cliApp:distZip` and `:apps:cliApp:distTar` ship both `plugin-toolkit` and `ptk` launchers in `bin/`.
- **Add to User PATH**:
  ```powershell
  ptk system install-cli            # Registers the CLI bin directory on Windows user PATH
  ptk system install-cli --print    # Prints the PATH registration command without applying changes
  ```

## Single-Instance Architecture (Hybrid Auto-Attach)

PluginToolkit enforces a single-instance lock (`.lock` + v2 JSON `.lock.info`). The CLI automatically adapts:

1. **Desktop App (or daemon/CLI host) is running**: `ptk` attaches over authenticated loopback JSON-RPC 2.0 (`127.0.0.1:<port>` with constant-time token verification), sharing live jobs, loaded plugins, and caches without lock conflicts.
2. **No host is running**: `ptk` acquires `.lock` as `ownerType=CLI`, boots a minimal scoped Koin runtime matching the command's profile (`MINIMAL`, `PLUGINS_METADATA`, or `FULL_RUNTIME`), and starts a short-lived `LocalJsonRpcServer` so concurrent CLI invocations or a newly opened Desktop App can inspect its status.

Override this behavior with `--attach` (require an existing host) or `--standalone` (force in-process execution).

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

Secrets are masked as `********` by default unless `--reveal-secrets` is explicitly passed.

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

## Scripting Examples

```powershell
# Machine-readable status against an isolated portable directory
ptk --portable-dir .\sandbox --json system status

# Execute a capability with JSON parameters from stdin and save output
'{"input":"photo.png"}' | ptk --json cap run com.example.img resize --stdin-params --out result.txt

# Stream NDJSON progress events for a running job
ptk --ndjson job watch <job-id>

# Export a Draft 2020-12 JSON Schema for automation / future MCP tooling
ptk cap info com.example.img resize --schema
```

## Architecture & Future Compatibility

- **`stdout` Purity**: All Kermit logs, SLF4J SimpleLogger output, prompts, and errors are routed strictly to `stderr` so `stdout` stays clean for `--json`, `--ndjson`, pipes, and future MCP `stdio` transport.
- **Control Plane Separation**: `:shared:control` cleanly decouples RPC models, `ToolkitClient`, `InProcessToolkitClient`, `RemoteJsonRpcToolkitClient`, and `LocalJsonRpcServer` from UI/CLI layers, enabling future interactive TUI (e.g., Mosaic) and MCP server frontends without duplicating business logic.
