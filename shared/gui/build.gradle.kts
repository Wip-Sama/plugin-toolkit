import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.security.MessageDigest
import javax.inject.Inject
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.compose.hot.reload)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.kover)
}

val jvmToolchainVersion = 21

kotlin {
    jvmToolchain(jvmToolchainVersion)
    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
    }
    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_21)
        }
    }

    sourceSets {
        commonMain.dependencies {
            implementation(project(":shared:core"))
            implementation(project(":shared:logic"))
            implementation(project(":plugin-api"))
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.material3)
            implementation(libs.material.kolor)
            implementation(libs.compose.material3.adaptive.navigation.suite)
            implementation(libs.compose.material3.adaptive)
            implementation(libs.compose.material3.adaptive.layout)
            implementation(libs.compose.material3.adaptive.navigation)
            implementation(compose.materialIconsExtended)
            implementation(libs.compose.ui)
            implementation(libs.compose.ui.tooling.preview)
            implementation(libs.compose.components.resources)
            implementation(libs.androidx.lifecycle.viewmodel.compose)
            implementation(libs.androidx.lifecycle.runtime.compose)
            api(libs.navigation3.ui)
            implementation(libs.lifecycle.nav3)
            implementation(project.dependencies.platform(libs.koin.bom))
            implementation(libs.koin.core)
            implementation(libs.koin.compose)
            implementation(libs.koin.compose.viewmodel)
            implementation(libs.filekit.dialogs)

            implementation(libs.filekit.dialogs.compose)
            implementation(libs.coil.compose)
            implementation(libs.kermit)
            implementation(libs.ktor.client.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.io.core)
            implementation(libs.kotlinx.datetime)
        }



        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.mockk)
            implementation(libs.koin.test)
        }
        jvmMain.dependencies {
            implementation(compose.desktop.currentOs)
            implementation(libs.jna)
            implementation(libs.jna.platform)
            implementation(libs.dbus.java.core)
            implementation(libs.kotlinx.coroutines.swing)
        }
        jvmTest.dependencies {
            implementation(libs.compose.ui.test.junit4)
        }
    }
}

compose.resources {
    packageOfResClass = "plugintoolkit.composeapp.generated.resources"
    publicResClass = true
}

composeCompiler {
    stabilityConfigurationFiles.add(layout.projectDirectory.file("compose_stability.conf"))
}

// ── Native DLL build ───────────────────────────────────────────────────────────
// Builds toolkit-win-drag.dll from src/native/ via CMake (ExecOperations) and
// installs it into src/jvmMain/resources/windows/ for bundling in the JAR classpath.
//
// Run manually when the C++ source changes:
//   ./gradlew :shared:gui:buildNativeDll
//
// After rebuilding, update NativeDrag.EXPECTED_DLL_SHA256 with the logged SHA-256 hash.
// The pre-built DLL committed to resources is used for normal builds.
abstract class BuildNativeDllTask @Inject constructor(
    private val execOperations: ExecOperations
) : DefaultTask() {

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val nativeSrcDir: DirectoryProperty

    @get:Internal
    abstract val cmakeBuildDir: DirectoryProperty

    @get:OutputFile
    abstract val outputDll: RegularFileProperty

    @get:Input
    abstract val javaHomePath: Property<String>

    @get:Input
    abstract val windowsHost: Property<Boolean>

    @TaskAction
    fun buildDll() {
        val srcDir = nativeSrcDir.get().asFile
        val buildDir = cmakeBuildDir.get().asFile
        val targetDll = outputDll.get().asFile
        val resolvedJavaHome = javaHomePath.get()

        buildDir.mkdirs()
        targetDll.parentFile.mkdirs()

        logger.lifecycle("NativeDll: Configuring (JAVA_HOME=${resolvedJavaHome.ifBlank { "<auto>" }})")
        val configureArgs = buildList {
            add("cmake")
            add("-S")
            add(srcDir.absolutePath)
            add("-B")
            add(buildDir.absolutePath)
            add("-DCMAKE_BUILD_TYPE=Release")
            if (resolvedJavaHome.isNotBlank()) {
                add("-DJAVA_HOME=$resolvedJavaHome")
            }
        }
        execOperations.exec {
            commandLine(configureArgs)
        }

        logger.lifecycle("NativeDll: Building...")
        execOperations.exec {
            commandLine(
                "cmake",
                "--build", buildDir.absolutePath,
                "--config", "Release"
            )
        }

        val builtDll = buildDir.walk().firstOrNull { it.isFile && it.name == "toolkit-win-drag.dll" }
            ?: error("toolkit-win-drag.dll not found under $buildDir after build")
        builtDll.copyTo(targetDll, overwrite = true)

        val digest = MessageDigest.getInstance("SHA-256")
            .digest(targetDll.readBytes())
            .joinToString("") { byte -> "%02x".format(byte) }
        logger.lifecycle("NativeDll: Installed → $targetDll")
        logger.lifecycle("NativeDll: SHA-256 = $digest (update NativeDrag.EXPECTED_DLL_SHA256 if changed)")
    }
}

val isWindowsHostProvider = providers.systemProperty("os.name")
    .map { it.lowercase().contains("win") }
    .orElse(false)
val resolvedJavaHomeProvider = providers.systemProperty("java.home")
    .orElse(providers.environmentVariable("JAVA_HOME"))
    .orElse("")
    .map { raw ->
        if (raw.isBlank()) {
            ""
        } else {
            val file = File(raw)
            if (file.name.equals("jre", ignoreCase = true)) file.parentFile.absolutePath else file.absolutePath
        }
    }

tasks.register<BuildNativeDllTask>("buildNativeDll") {
    group = "build"
    description = "Compiles toolkit-win-drag.dll via CMake using Gradle ExecOperations (Windows only, requires CMake in PATH)"
    windowsHost.set(isWindowsHostProvider)
    onlyIf { (it as BuildNativeDllTask).windowsHost.get() }

    nativeSrcDir.set(layout.projectDirectory.dir("src/native"))
    cmakeBuildDir.set(layout.buildDirectory.dir("native-cmake"))
    outputDll.set(layout.projectDirectory.file("src/jvmMain/resources/windows/toolkit-win-drag.dll"))
    javaHomePath.set(resolvedJavaHomeProvider)
}
