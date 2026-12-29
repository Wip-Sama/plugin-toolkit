import org.gradle.api.DefaultTask
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.TaskAction
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.compose.hot.reload)
    alias(libs.plugins.kover)
}

val jvmToolchainVersion = 21

// Drive the bundled target plugin strictly via Gradle properties (-PtargetPlugin=:plugins:myPlugin)
// rather than mutating dependencies from gradle.startParameter.taskNames (P2-8 / P2-19).
val targetPlugin = providers.gradleProperty("targetPlugin")
    .map { it.trim() }
    .filter { it.isNotEmpty() }
    .orElse(":plugins:completeExample")
    .get()

val targetPluginShortName = targetPlugin.substringAfterLast(":")

val appName = providers.gradleProperty("appName")
    .map { it.trim() }
    .filter { it.isNotEmpty() }
    .orElse(
        when (targetPluginShortName) {
            "completeExample" -> "CompleteExample"
            "minimalExample" -> "MinimalExample"
            else -> targetPluginShortName.replaceFirstChar {
                if (it.isLowerCase()) it.titlecase() else it.toString()
            }
        }
    )
    .get()

kotlin {
    jvmToolchain(jvmToolchainVersion)
    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_21)
        }
    }

    sourceSets {
        jvmMain.dependencies {
            api(project(":shared:gui"))
            api(project(":plugin-api"))
            implementation(project(":shared:core"))
            implementation(project(":shared:logic"))
            implementation(compose.desktop.currentOs)
            implementation(libs.kotlinx.coroutines.swing)
            implementation(libs.slf4j.simple)
            implementation(libs.kermit)
            implementation(project.dependencies.platform(libs.koin.bom))
            implementation(libs.koin.core)
            implementation(libs.koin.compose)
            implementation(libs.koin.compose.viewmodel)
            implementation(libs.compose.components.resources)
            implementation(libs.kotlinx.io.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.androidx.lifecycle.viewmodel)
            implementation(libs.androidx.lifecycle.viewmodel.compose)
            implementation(project(targetPlugin))
        }

        jvmTest.dependencies {
            implementation(libs.compose.ui.test.junit4)
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.koin.test)
        }
    }
}

compose.desktop {
    application {
        mainClass = "org.wip.plugintoolkit.standalone.StandaloneMainKt"

        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb, TargetFormat.Exe)
            packageName = appName
            packageVersion = libs.versions.app.get().substringBefore("-")
            vendor = "Wip-Sama"
            description = "$appName Standalone Application"

            windows {
                upgradeUuid = "a6873dc2-4e4b-4c07-b2e1-872f9011de9a"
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
                "jdk.management",
                "jdk.net",
                "jdk.security.auth",
                "java.prefs",
                "jdk.crypto.ec",
                "jdk.crypto.cryptoki",
                "java.desktop",
                "java.xml",
                "java.scripting",
                "java.logging",
                "jdk.charsets",
                "jdk.localedata",
                "jdk.zipfs"
            )
        }

        val pluginJarProp = providers.gradleProperty("pluginJar")
            .map { it.trim() }
            .orNull
        val extraJvmArgs = mutableListOf("-Xmx2G")
        if (!pluginJarProp.isNullOrEmpty()) {
            extraJvmArgs.add("-Dplugin.jar=$pluginJarProp")
        }
        jvmArgs(*extraJvmArgs.toTypedArray())

        buildTypes.release.proguard {
            obfuscate.set(false)
            configurationFiles.from(project.file("../desktopApp/compose-desktop.pro"))
        }
    }
}

abstract class GeneratePortableMarkerTask : DefaultTask() {
    @get:OutputFile
    abstract val markerFile: RegularFileProperty

    @TaskAction
    fun generate() {
        val file = markerFile.get().asFile
        file.parentFile.mkdirs()
        file.writeText("portable=true\n", Charsets.UTF_8)
    }
}

val generatePortableMarker = tasks.register<GeneratePortableMarkerTask>("generatePortableMarker") {
    group = "compose desktop"
    description = "Generates the .portable marker file for portable ZIP distributions."
    markerFile.set(layout.buildDirectory.file("tmp/portable-marker/.portable"))
}

val platformNameProvider = providers.systemProperty("os.name")
    .orElse("")
    .map { raw ->
        val osName = raw.lowercase()
        when {
            osName.contains("win") -> "windows"
            osName.contains("mac") -> "macos"
            else -> "linux"
        }
    }

tasks.register<Zip>("packagePortableZip") {
    group = "compose desktop"
    description = "Packages a portable zip distribution containing the standalone plugin application and a .portable marker file."

    dependsOn(tasks.named("createDistributable"), generatePortableMarker)

    archiveBaseName.set(platformNameProvider.map { "$appName-$it-portable" })
    archiveVersion.set(libs.versions.app.get())
    destinationDirectory.set(layout.buildDirectory.dir("compose/binaries/main/portable"))
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE

    from(layout.buildDirectory.dir("compose/binaries/main/app/$appName")) {
        into(appName)
    }

    from(generatePortableMarker.flatMap { it.markerFile }) {
        into(appName)
    }
}
