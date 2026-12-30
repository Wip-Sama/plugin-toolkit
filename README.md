# PluginToolkit

This is a modular Kotlin Multiplatform project targeting Desktop (JVM) and Headless CLI.

## Module Structure

### Shared Modules
- [**`:shared:core`**](./shared/core): Foundational pure Kotlin data models, IO utilities, system configurations, single-instance locking (`AppLockManager`), and coroutine dispatchers. Zero UI dependencies.
- [**`:shared:logic`**](./shared/logic): Headless core business domain logic including `PluginManager`, `JobManager`, `FlowEngine`, execution/transfer/repository services, security, sandboxing, and repositories.
- [**`:shared:control`**](./shared/control): Control-plane protocol, DTOs, `ToolkitClient` abstraction, in-process & remote JSON-RPC 2.0 implementations, and Hybrid Auto-Attach connector shared by Desktop GUI, CLI, and future TUI/MCP clients.
- [**`:shared:gui`**](./shared/gui): Compose Multiplatform UI components, themes (`ToolkitTheme`), screens, ViewModels, and localized Compose resources.

### Applications
- [**`:apps:desktopApp`**](./apps/desktopApp): Standalone Compose Multiplatform desktop runner with AWT/Swing splash screen, system tray support, local JSON-RPC IPC server, bundled CLI (`plugin-toolkit` / `ptk`), and native packaging.
- [**`:apps:cliApp`**](./apps/cliApp): Full-parity headless CLI (`plugin-toolkit` / `ptk`) powered by Clikt & Mordant with `--json`/`--ndjson` automation output and automatic IPC attachment to running Desktop instances. See [`docs/CLI.md`](./docs/CLI.md).

### Plugin API & Examples
- [**`:plugin-api`**](./plugin-api): Public API interfaces, models, and KSP processor contracts for developing 3rd-party plugins.
- [**`:plugins:minimalExample`**](./plugins/minimalExample): Minimal sample plugin demonstrating baseline metadata, lifecycle hooks, and simple capabilities.
- [**`:plugins:completeExample`**](./plugins/completeExample): Full-featured reference plugin showcasing all available Plugin API features (settings, workflows, custom capabilities, security sandboxing).

---

### Running the Desktop Application

To build and run the development version of the desktop application:
- **macOS / Linux:**
  ```shell
  ./gradlew :apps:desktopApp:run
  ```
- **Windows:**
  ```shell
  .\gradlew.bat :apps:desktopApp:run
  ```

### Running in Isolated Portable Dev Mode (Recommended for Testing)

To avoid reading or modifying your global user installation directory, run the toolkit inside an isolated portable sandbox (`apps/desktopApp/build/portable-sandbox`) with `minimalExample`, `completeExample`, and the local dev repository automatically staged and loaded:
- **Run portable dev sandbox:**
  ```shell
  .\gradlew.bat :apps:desktopApp:runPortable
  ```
- **Reset portable sandbox data before launch:**
  ```shell
  .\gradlew.bat :apps:desktopApp:runPortable -PcleanPortable=true
  ```
- **Run with Compose Hot Reload in portable mode:**
  ```shell
  .\gradlew.bat :apps:desktopApp:hotRunJvm -Pportable=true
  ```
- **Run pure portable mode (without auto-loading example plugins):**
  ```shell
  .\gradlew.bat :apps:desktopApp:runPortable -PdevExamples=false
  ```
- **Build only the local example plugin repository (`build/local-plugin-repo/index.json`):**
  ```shell
  .\gradlew.bat :buildLocalPluginRepo
  ```

Direct CLI flags and JVM properties are also supported: `--portable`, `--portable-dir=<path>`, `--dev-plugin=<jarPath>`, `--dev-repo=<indexJsonPath>` (or `-Dplugintoolkit.portable=true`, `-Dplugintoolkit.portable.dir=<path>`, `-Dplugintoolkit.dev.plugins=<paths>`, `-Dplugintoolkit.dev.repo=<path>`).

### Running & Testing the Headless CLI

The CLI is exposed as `plugin-toolkit` (with short alias `ptk`) and supports Hybrid Auto-Attach to a running Desktop instance as well as standalone execution. See the complete usage, workflow, and testing guide in [**`docs/CLI.md`**](./docs/CLI.md).
- **Help / Commands:**
  ```shell
  .\gradlew.bat :apps:cliApp:run --args="--help"
  ```
- **System Status (JSON):**
  ```shell
  .\gradlew.bat :apps:cliApp:run --args="--json system status"
  ```
- **List Installed Plugins & Capabilities:**
  ```shell
  .\gradlew.bat :apps:cliApp:run --args="plugin list"
  .\gradlew.bat :apps:cliApp:run --args="cap list"
  ```
- **Build Standalone CLI Distribution (`bin/plugin-toolkit` & `bin/ptk`):**
  ```shell
  .\gradlew.bat :apps:cliApp:installDist :apps:cliApp:distZip
  ```
- **Run CLI & Control-Plane Unit Tests:**
  ```shell
  .\gradlew.bat :apps:cliApp:test :shared:control:jvmTest --console=plain
  ```

---

### Example Plugins

Example plugin implementations are located in the [`plugins/`](./plugins) directory:
- [**`plugins/minimalExample`**](./plugins/minimalExample): A minimal working plugin implementation.
- [**`plugins/completeExample`**](./plugins/completeExample): A complete reference plugin showcasing all capabilities and configurations.

To build a plugin JAR:
```shell
.\gradlew.bat :plugins:completeExample:jar
.\gradlew.bat :plugins:minimalExample:jar
```
The compiled plugin JARs will be generated in `plugins/<pluginName>/build/libs/`.

---

## Execution Engine & Concurrency (PluginToolkit)

The internal job execution engine (`FlowEngine` and `JobWorker`) enforces strict concurrency policies to maintain stability:

- **Cooperative Cancellation**: Long-running synchronous system flows implement `yield()` at each step, ensuring that UI or user-requested cancellations tear down coroutines instantly without leaking resources.
- **Resource Starvation Prevention**: All 3rd-party plugin invocations run in isolated `Dispatchers.IO` threads.
- **Recursion Depth Limits**: Deep subflow execution limits stack frame depth to prevent JVM StackOverflow.
- **Configurable Capabilities Policies**: Transient network execution failures in plugins automatically back off and retry up to `maxRetries` (configurable in app settings) with strict execution timeouts.

---

## Testing, Coverage & CI/CD

### Running All Tests & Coverage Locally

Run every module's test suite, generate merged Kover HTML/XML coverage reports, print the total line coverage, and verify the minimum coverage threshold (`10%`) with a single command:
- **Windows:**
  ```shell
  .\gradlew.bat verifyAll
  ```
- **macOS / Linux:**
  ```shell
  ./gradlew verifyAll
  ```

Generated reports are written to:
- **HTML report:** `build/reports/kover/html/index.html`
- **XML report:** `build/reports/kover/report.xml`

To run the release helper script unit tests:
```shell
python -m unittest discover -s scripts -p "test_*.py" -v
```

### CI / CD Workflows

- **CI (`.github/workflows/ci.yml`)**: Runs on all non-`master` branch pushes (`dev`, feature branches, etc.) and on pull requests targeting `master` or `dev`. Executes Python script tests and `./gradlew verifyAll` (tests + Kover coverage threshold) and uploads the coverage report.
- **CD (`.github/workflows/release.yml`)**: Runs on pushes to `master` (or manual dispatch) in strictly gated stages:
  1. `verify` — runs script tests and `./gradlew verifyAll` (including the minimum coverage gate).
  2. `build` — packages Desktop and CLI distributions only if `verify` passes.
  3. `release` & `publish-api` — creates the GitHub Release and publishes `:plugin-api` only if `build` passes.
  4. `deploy-docs` — invokes `.github/workflows/deploy-docs.yml` to build and deploy Dokka API docs to GitHub Pages only after the release succeeds.