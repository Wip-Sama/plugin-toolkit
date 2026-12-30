import org.gradle.api.DefaultTask
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.dokka)
    alias(libs.plugins.buildkonfig)
    alias(libs.plugins.kover)
    id("maven-publish")
}

buildkonfig {
    packageName = "org.wip.plugintoolkit.api"
    objectName = "ApiConfig"
    exposeObjectWithName = "ApiConfig"

    defaultConfigs {
        buildConfigField(
            com.codingfeline.buildkonfig.compiler.FieldSpec.Type.STRING,
            "VERSION",
            libs.versions.app.get()
        )
    }
}


group = "org.wip.plugintoolkit"
version = libs.versions.app.get()

val jvmToolchainVersion = 21

kotlin {
    jvmToolchain(jvmToolchainVersion)
    jvm {
        compilerOptions {
            jvmTarget = JvmTarget.JVM_21
        }
    }
    sourceSets {
        commonMain.dependencies {
            api(libs.kotlinx.serialization.json)
            api(libs.kotlinx.coroutines.core)
            api(project.dependencies.platform(libs.koin.bom))
            api(libs.koin.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}

publishing {
    repositories {
        maven {
            name = "GitHubPackages"
            url = uri("https://maven.pkg.github.com/Wip-Sama/plugin-toolkit")
            credentials {
                username = System.getenv("GITHUB_ACTOR")
                password = System.getenv("GITHUB_TOKEN")
            }
        }
    }
}

abstract class PrepareDokkaIncludesTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceFiles: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val targetDir = outputDir.get().asFile
        targetDir.mkdirs()
        sourceFiles.files.forEach { src ->
            val raw = src.readText(Charsets.UTF_8)
            val trimmed = raw.trimStart()
            val normalized = if (trimmed.startsWith("# Module ") || trimmed.startsWith("# Package ")) {
                raw
            } else {
                "# Module plugin-api\n\n$raw"
            }
            targetDir.resolve(src.name).writeText(normalized, Charsets.UTF_8)
        }
    }
}

val prepareDokkaModuleIncludes = tasks.register<PrepareDokkaIncludesTask>("prepareDokkaModuleIncludes") {
    sourceFiles.from(
        project.rootProject.file("docs/InteractivePlugins.md"),
        project.rootProject.file("docs/STANDALONE_PLUGINS.md")
    )
    outputDir.set(layout.buildDirectory.dir("generated/dokkaIncludes"))
}

val minLineCoveragePercent = 70

kover {
    reports {
        total {
            verify {
                onCheck = true
                rule("Minimum plugin-api line coverage") {
                    minBound(minLineCoveragePercent)
                }
            }
        }
    }
}

dokka {
    dokkaSourceSets.configureEach {
        includes.from(
            project.rootProject.file("docs/PluginDevelopment.md"),
            project.rootProject.file("docs/Generators.md"),
            project.rootProject.file("docs/SemanticTypes.md"),
            project.rootProject.file("docs/PluginMigrations.md"),
            project.rootProject.file("docs/plugin_security_and_signing_guide.md"),
            project.rootProject.file("docs/PluginRepositories.md"),
            project.rootProject.file("docs/FlowEditor.md"),
            prepareDokkaModuleIncludes.flatMap { it.outputDir.file("InteractivePlugins.md") },
            prepareDokkaModuleIncludes.flatMap { it.outputDir.file("STANDALONE_PLUGINS.md") }
        )
    }
}
