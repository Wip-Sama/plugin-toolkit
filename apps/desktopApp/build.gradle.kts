import java.io.File
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.JavaExec
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.jvm.tasks.Jar
import org.gradle.process.CommandLineArgumentProvider
import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.compose.hot.reload)
    alias(libs.plugins.buildkonfig)
    alias(libs.plugins.kover)
}

kotlin {
    jvm()

    sourceSets {
        jvmMain.dependencies {
            api(project(":shared:gui"))
            implementation(project(":shared:core"))
            implementation(project(":shared:logic"))
            implementation(project(":shared:control"))
            implementation(project(":plugin-api"))
            implementation(compose.desktop.currentOs)
            implementation(libs.kotlinx.coroutines.swing)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.slf4j.simple)
            implementation(libs.kermit)
            implementation(project.dependencies.platform(libs.koin.bom))
            implementation(libs.koin.core)
            implementation(libs.koin.compose)
            implementation(libs.koin.compose.viewmodel)
            implementation(libs.compose.components.resources)
            implementation(libs.kotlinx.io.core)
            implementation(libs.androidx.lifecycle.viewmodel)
            implementation(libs.androidx.lifecycle.viewmodel.compose)
        }

        jvmTest.dependencies {
            implementation(libs.compose.ui.test.junit4)
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.client.mock)
        }

    }
}

buildkonfig {
    packageName = "org.wip.plugintoolkit"
    objectName = "AppConfig"

    defaultConfigs {
        buildConfigField(
            com.codingfeline.buildkonfig.compiler.FieldSpec.Type.STRING,
            "VERSION",
            libs.versions.app.get()
        )
        buildConfigField(
            com.codingfeline.buildkonfig.compiler.FieldSpec.Type.STRING,
            "MIN_COMPATIBLE_PLUGIN_VERSION",
            libs.versions.min.compatible.plugin.version.get()
        )
    }
}

compose.desktop {
    application {
        mainClass = "org.wip.plugintoolkit.MainKt"

        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb, TargetFormat.Exe)
            packageName = "PluginToolkit"
            packageVersion = libs.versions.app.get().substringBefore("-")
            vendor = "Wip-Sama"
            description = "A working toolkit for using plugins."
            includeAllModules = true

            windows {
                upgradeUuid = "8ddd074e-db0a-4ae3-ba98-35013c6ae5cc"
                iconFile.set(project.file("../../shared/gui/src/commonMain/composeResources/files/app_logo.ico"))
            }
            macOS {
                iconFile.set(project.file("../../shared/gui/src/commonMain/composeResources/drawable/icon.icns"))
            }
            linux {
                iconFile.set(project.file("../../shared/gui/src/commonMain/composeResources/drawable/icon.png"))
            }
            modules(
                "java.instrument",
                "jdk.unsupported",
                "java.naming",
                "java.sql",
                "java.management",
                "jdk.crypto.ec",
                "java.desktop",
                "java.xml",
                "java.scripting",
                "java.logging",
                "jdk.charsets"
            )
            appResourcesRootDir.set(layout.buildDirectory.dir("compose/app-resources"))
        }

        jvmArgs("-Dcompose.desktop.verbose=true", "-Xmx2G")

        buildTypes.release.proguard {
            obfuscate.set(false)
            configurationFiles.from(project.file("compose-desktop.pro"))
        }
    }
}

abstract class StageBundledCliTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val cliDistDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun stage() {
        val targetRoot = outputDir.get().asFile
        if (targetRoot.exists()) {
            targetRoot.deleteRecursively()
        }
        val libOut = File(targetRoot, "lib").apply { mkdirs() }
        val binOut = File(targetRoot, "bin").apply { mkdirs() }

        val srcLib = File(cliDistDir.get().asFile, "lib")
        srcLib.listFiles()?.filter { it.isFile && it.extension.equals("jar", ignoreCase = true) }?.forEach { jar ->
            jar.copyTo(File(libOut, jar.name), overwrite = true)
        }

        val winLauncher = buildWindowsLauncher()
        val unixLauncher = buildUnixLauncher()
        listOf("plugin-toolkit", "ptk").forEach { name ->
            File(binOut, "$name.bat").writeText(winLauncher, Charsets.UTF_8)
            val shFile = File(binOut, name)
            shFile.writeText(unixLauncher, Charsets.UTF_8)
            shFile.setExecutable(true, false)
        }
    }

    private fun buildWindowsLauncher(): String = """
        @echo off
        setlocal
        set "CLI_BIN=%~dp0"
        for %%I in ("%CLI_BIN%..") do set "CLI_HOME=%%~fI"

        set "JAVA_CMD="
        for %%R in ("%CLI_HOME%\.." "%CLI_HOME%\..\..\..") do (
            if not defined JAVA_CMD if exist "%%~fR\runtime\bin\java.exe" (
                set "JAVA_CMD=%%~fR\runtime\bin\java.exe"
                set "APP_ROOT=%%~fR"
            )
        )
        if not defined JAVA_CMD if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" set "JAVA_CMD=%JAVA_HOME%\bin\java.exe"
        if not defined JAVA_CMD set "JAVA_CMD=java"

        set "PORTABLE_ARGS="
        if defined APP_ROOT if exist "%APP_ROOT%\.portable" (
            set "PORTABLE_ARGS=-Dplugintoolkit.portable=true "-Dplugintoolkit.portable.dir=%APP_ROOT%""
        )
        if not defined PORTABLE_ARGS (
            for %%R in ("%CLI_HOME%\.." "%CLI_HOME%\..\..\..") do (
                if not defined PORTABLE_ARGS if exist "%%~fR\.portable" (
                    set "PORTABLE_ARGS=-Dplugintoolkit.portable=true "-Dplugintoolkit.portable.dir=%%~fR""
                )
            )
        )

        "%JAVA_CMD%" --enable-native-access=ALL-UNNAMED %PORTABLE_ARGS% -cp "%CLI_HOME%\lib\*" org.wip.plugintoolkit.cli.MainKt %*
        exit /b %ERRORLEVEL%
    """.trimIndent().replace("\n", "\r\n") + "\r\n"

    private fun buildUnixLauncher(): String {
        val d = '$'
        return """
        #!/bin/sh
        SCRIPT_DIR="${d}(CDPATH= cd -- "${d}(dirname -- "${d}0")" && pwd)"
        CLI_HOME="${d}(CDPATH= cd -- "${d}SCRIPT_DIR/.." && pwd)"

        JAVA_CMD=""
        APP_ROOT=""
        for candidate in "${d}CLI_HOME/.." "${d}CLI_HOME/../.." "${d}CLI_HOME/../../.."; do
            if [ -z "${d}JAVA_CMD" ] && [ -x "${d}candidate/lib/runtime/bin/java" ]; then
                JAVA_CMD="${d}candidate/lib/runtime/bin/java"
                APP_ROOT="${d}(CDPATH= cd -- "${d}candidate" && pwd)"
            elif [ -z "${d}JAVA_CMD" ] && [ -x "${d}candidate/runtime/Contents/Home/bin/java" ]; then
                JAVA_CMD="${d}candidate/runtime/Contents/Home/bin/java"
                APP_ROOT="${d}(CDPATH= cd -- "${d}candidate" && pwd)"
            fi
        done

        if [ -z "${d}JAVA_CMD" ] && [ -n "${d}JAVA_HOME" ] && [ -x "${d}JAVA_HOME/bin/java" ]; then
            JAVA_CMD="${d}JAVA_HOME/bin/java"
        fi
        if [ -z "${d}JAVA_CMD" ]; then
            JAVA_CMD="java"
        fi

        if [ -n "${d}APP_ROOT" ] && [ -f "${d}APP_ROOT/.portable" ]; then
            exec "${d}JAVA_CMD" --enable-native-access=ALL-UNNAMED "-Dplugintoolkit.portable=true" "-Dplugintoolkit.portable.dir=${d}APP_ROOT" -cp "${d}CLI_HOME/lib/*" org.wip.plugintoolkit.cli.MainKt "${d}@"
        fi
        for candidate in "${d}CLI_HOME/.." "${d}CLI_HOME/../.." "${d}CLI_HOME/../../.."; do
            if [ -f "${d}candidate/.portable" ]; then
                RESOLVED_ROOT="${d}(CDPATH= cd -- "${d}candidate" && pwd)"
                exec "${d}JAVA_CMD" --enable-native-access=ALL-UNNAMED "-Dplugintoolkit.portable=true" "-Dplugintoolkit.portable.dir=${d}RESOLVED_ROOT" -cp "${d}CLI_HOME/lib/*" org.wip.plugintoolkit.cli.MainKt "${d}@"
            fi
        done

        exec "${d}JAVA_CMD" --enable-native-access=ALL-UNNAMED -cp "${d}CLI_HOME/lib/*" org.wip.plugintoolkit.cli.MainKt "${d}@"
        """.trimIndent() + "\n"
    }
}

val stageBundledCli = tasks.register<StageBundledCliTask>("stageBundledCli") {
    group = "compose desktop"
    description = "Stages the CLI runtime JARs and JRE-aware launchers (plugin-toolkit / ptk) for Desktop packaging."
    dependsOn(":apps:cliApp:installDist")
    cliDistDir.set(project(":apps:cliApp").layout.buildDirectory.dir("install/plugin-toolkit"))
    outputDir.set(layout.buildDirectory.dir("compose/app-resources/common/cli"))
}

tasks.matching { it.name == "prepareAppResources" }.configureEach {
    dependsOn(stageBundledCli)
}

val packagePortableZip = tasks.register<Zip>("packagePortableZip") {
    group = "compose desktop"
    description = "Packages a portable zip distribution containing the application, bundled CLI (cli/bin/ptk), and a .portable marker file."

    dependsOn(tasks.named("createDistributable"), stageBundledCli)

    val appName = "PluginToolkit"
    val osName = System.getProperty("os.name", "").lowercase()
    val platformName = when {
        osName.contains("win") -> "windows"
        osName.contains("mac") -> "macos"
        else -> "linux"
    }

    archiveBaseName.set("$appName-$platformName-portable")
    archiveVersion.set(libs.versions.app.get())
    destinationDirectory.set(layout.buildDirectory.dir("compose/binaries/main/portable"))
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE

    from(layout.buildDirectory.dir("compose/binaries/main/app/$appName")) {
        into(appName)
        exclude("app/resources/cli/**")
        exclude("Contents/Resources/cli/**")
        exclude("lib/app/resources/cli/**")
    }

    from(stageBundledCli.flatMap { it.outputDir }) {
        into("$appName/cli")
    }

    val markerDir = layout.buildDirectory.dir("tmp/portable-marker")
    doFirst {
        val markerFile = markerDir.get().asFile.resolve(".portable")
        markerFile.parentFile.mkdirs()
        markerFile.writeText("portable=true\n")
    }
    from(markerDir) {
        into(appName)
        include(".portable")
    }
}

abstract class PreparePortableSandboxTask : DefaultTask() {
    @get:Input
    abstract val cleanData: Property<Boolean>

    @get:OutputDirectory
    abstract val sandboxDir: DirectoryProperty

    @TaskAction
    fun prepare() {
        val dir = sandboxDir.get().asFile
        if (cleanData.get()) {
            val dataDir = File(dir, "data")
            if (dataDir.exists()) {
                dataDir.deleteRecursively()
                logger.lifecycle("Cleaned portable sandbox data directory: ${dataDir.absolutePath}")
            }
        }
        dir.mkdirs()
        File(dir, ".portable").writeText("portable=true\n", Charsets.UTF_8)
    }
}

class PortableDevJvmArgsProvider(
    private val sandboxDir: Provider<Directory>,
    private val loadDevExamples: Provider<Boolean>,
    private val minimalJar: Provider<RegularFile>,
    private val completeJar: Provider<RegularFile>,
    private val localRepoIndex: Provider<RegularFile>
) : CommandLineArgumentProvider {
    override fun asArguments(): Iterable<String> {
        val args = mutableListOf(
            "-Dplugintoolkit.portable=true",
            "-Dplugintoolkit.portable.dir=${sandboxDir.get().asFile.absolutePath}"
        )
        if (loadDevExamples.get()) {
            val pluginsValue = listOf(
                minimalJar.get().asFile.absolutePath,
                completeJar.get().asFile.absolutePath
            ).joinToString(File.pathSeparator)
            args.add("-Dplugintoolkit.dev.plugins=$pluginsValue")
            args.add("-Dplugintoolkit.dev.repo=${localRepoIndex.get().asFile.absolutePath}")
        }
        return args
    }
}

evaluationDependsOn(":plugins:minimalExample")
evaluationDependsOn(":plugins:completeExample")

val portableSandboxDir = layout.buildDirectory.dir("portable-sandbox")
val cleanPortableProp = providers.gradleProperty("cleanPortable").map { it.toBoolean() }.orElse(false)
val devExamplesProp = providers.gradleProperty("devExamples").map { it.toBoolean() }.orElse(true)
val portableProp = providers.gradleProperty("portable").map { it.toBoolean() }.orElse(false)

val minimalExampleJar = project(":plugins:minimalExample").tasks.named<Jar>("jar").flatMap { it.archiveFile }
val completeExampleJar = project(":plugins:completeExample").tasks.named<Jar>("jar").flatMap { it.archiveFile }
val localRepoIndexFile = rootProject.layout.buildDirectory.file("local-plugin-repo/index.json")

val preparePortableSandbox = tasks.register<PreparePortableSandboxTask>("preparePortableSandbox") {
    group = "application"
    description = "Prepares an isolated portable sandbox directory under build/portable-sandbox and builds dev plugins/local repo."
    cleanData.set(cleanPortableProp)
    sandboxDir.set(portableSandboxDir)
    if (devExamplesProp.get()) {
        dependsOn(":plugins:minimalExample:jar", ":plugins:completeExample:jar", ":buildLocalPluginRepo")
    }
}

val jvmMainCompilation = kotlin.jvm().compilations.getByName("main")

tasks.register<JavaExec>("runPortable") {
    group = "application"
    description = "Runs PluginToolkit in an isolated portable sandbox (build/portable-sandbox), auto-loading minimalExample, completeExample, and the local repository."
    dependsOn(preparePortableSandbox)
    mainClass.set("org.wip.plugintoolkit.MainKt")
    classpath(jvmMainCompilation.output.allOutputs, jvmMainCompilation.runtimeDependencyFiles)
    workingDir(portableSandboxDir.map { it.asFile })
    jvmArgs("-Dcompose.desktop.verbose=true", "-Xmx2G")
    jvmArgumentProviders.add(
        PortableDevJvmArgsProvider(
            sandboxDir = portableSandboxDir,
            loadDevExamples = devExamplesProp,
            minimalJar = minimalExampleJar,
            completeJar = completeExampleJar,
            localRepoIndex = localRepoIndexFile
        )
    )
}

if (portableProp.get()) {
    tasks.withType<JavaExec>().configureEach {
        if (name == "run" || name.startsWith("hotRun")) {
            dependsOn(preparePortableSandbox)
            jvmArgumentProviders.add(
                PortableDevJvmArgsProvider(
                    sandboxDir = portableSandboxDir,
                    loadDevExamples = devExamplesProp,
                    minimalJar = minimalExampleJar,
                    completeJar = completeExampleJar,
                    localRepoIndex = localRepoIndexFile
                )
            )
        }
    }
}
