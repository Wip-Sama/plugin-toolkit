import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile
import org.gradle.api.DefaultTask
import org.gradle.api.attributes.Category
import org.gradle.api.attributes.LibraryElements
import org.gradle.api.attributes.Usage
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.plugins.JavaPluginExtension
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

plugins {
    // this is necessary to avoid the plugins to be loaded multiple times
    // in each subproject's classloader
    alias(libs.plugins.compose.hot.reload) apply false
    alias(libs.plugins.compose.multiplatform) apply false
    alias(libs.plugins.compose.compiler) apply false
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.dokka) apply false
    alias(libs.plugins.kover)
    alias(libs.plugins.binary.compatibility.validator)
}

apiValidation {
    ignoredProjects += subprojects
        .filter { it.path != ":plugin-api" }
        .map { it.name }
}

val minTotalCoveragePercent = 50
val jvmToolchainVersion = 21

subprojects {
    pluginManager.withPlugin("java") {
        extensions.configure<JavaPluginExtension> {
            toolchain {
                languageVersion.set(JavaLanguageVersion.of(jvmToolchainVersion))
            }
        }
    }
    pluginManager.withPlugin("org.jetbrains.kotlin.multiplatform") {
        extensions.configure<KotlinMultiplatformExtension> {
            jvmToolchain(jvmToolchainVersion)
        }
    }
    pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
        extensions.configure<KotlinJvmProjectExtension> {
            jvmToolchain(jvmToolchainVersion)
        }
    }
    tasks.withType<KotlinJvmCompile>().configureEach {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_21)
        }
    }
}

kover {
    reports {
        total {
            xml {
                onCheck = true
            }
            html {
                onCheck = true
            }
            log {
                onCheck = true
            }
            verify {
                onCheck = true
                rule("Minimum total line coverage") {
                    minBound(minTotalCoveragePercent)
                }
            }
        }
    }
}

val minimalExamplePlugin = configurations.dependencyScope("minimalExamplePlugin")
val minimalExamplePluginJar = configurations.resolvable("minimalExamplePluginJar") {
    extendsFrom(minimalExamplePlugin.get())
    isTransitive = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category::class.java, Category.LIBRARY))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements::class.java, LibraryElements.JAR))
    }
}

val completeExamplePlugin = configurations.dependencyScope("completeExamplePlugin")
val completeExamplePluginJar = configurations.resolvable("completeExamplePluginJar") {
    extendsFrom(completeExamplePlugin.get())
    isTransitive = false
    attributes {
        attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage::class.java, Usage.JAVA_RUNTIME))
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category::class.java, Category.LIBRARY))
        attribute(LibraryElements.LIBRARY_ELEMENTS_ATTRIBUTE, objects.named(LibraryElements::class.java, LibraryElements.JAR))
    }
}

// Aggregate coverage from all subprojects into the root report
dependencies {
    kover(project(":shared:core"))
    kover(project(":shared:logic"))
    kover(project(":shared:control"))
    kover(project(":shared:gui"))
    kover(project(":plugin-api"))
    kover(project(":plugin-ksp"))
    kover(project(":apps:cliApp"))
    kover(project(":apps:desktopApp"))
    kover(project(":apps:standaloneRunner"))
    kover(project(":plugins:completeExample"))
    kover(project(":plugins:minimalExample"))
    add(minimalExamplePlugin.name, project(":plugins:minimalExample"))
    add(completeExamplePlugin.name, project(":plugins:completeExample"))
}

abstract class BuildLocalPluginRepoTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val minimalJarFiles: ConfigurableFileCollection

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val completeJarFiles: ConfigurableFileCollection

    @get:InputFile
    @get:Optional
    abstract val completeChangelog: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun generate() {
        val repoRoot = outputDir.get().asFile
        if (repoRoot.exists()) {
            repoRoot.deleteRecursively()
        }
        val pluginsRoot = File(repoRoot, "plugins").apply { mkdirs() }
        File(repoRoot, "flows").mkdirs()

        val pluginSpecs = listOf(
            Triple(minimalJarFiles.singleFile, "minimalExample", null),
            Triple(completeJarFiles.singleFile, "completeExample", completeChangelog.orNull?.asFile)
        )

        val slurper = JsonSlurper()
        val pluginEntries = pluginSpecs.map { (jarFile, baseName, changelogFile) ->
            val manifestText = readManifestFromJar(jarFile)
            @Suppress("UNCHECKED_CAST")
            val manifest = slurper.parseText(manifestText) as Map<String, Any?>
            @Suppress("UNCHECKED_CAST")
            val pluginMeta = manifest["plugin"] as Map<String, Any?>
            @Suppress("UNCHECKED_CAST")
            val requirements = manifest["requirements"] as? Map<String, Any?>

            val pkg = pluginMeta["id"].toString()
            val name = pluginMeta["name"].toString()
            val version = pluginMeta["version"].toString()
            val description = pluginMeta["description"]?.toString()
            val targetAppVersion = requirements?.get("targetAppVersion")?.toString()

            val targetDir = File(pluginsRoot, pkg).apply { mkdirs() }
            val destFileName = "$baseName-$version.jar"
            val destJar = File(targetDir, destFileName)
            jarFile.copyTo(destJar, overwrite = true)

            File(targetDir, "manifest.json").writeText(manifestText, Charsets.UTF_8)
            if (changelogFile != null && changelogFile.exists()) {
                changelogFile.copyTo(File(targetDir, "changelog.md"), overwrite = true)
            }

            linkedMapOf(
                "name" to name,
                "fileName" to destFileName,
                "description" to description,
                "pkg" to pkg,
                "version" to version,
                "minAppVersion" to targetAppVersion,
                "size" to destJar.length(),
                "hash" to computeSha256(destJar)
            )
        }

        val indexFile = File(repoRoot, "index.json")
        val indexPayload = linkedMapOf(
            "name" to "Local Dev Examples Repository",
            "url" to indexFile.absolutePath.replace('\\', '/'),
            "schemaVersion" to 1,
            "pluginsFolder" to "plugins",
            "flowsFolder" to "flows",
            "plugins" to pluginEntries,
            "flows" to emptyList<Any>()
        )
        indexFile.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(indexPayload)) + "\n", Charsets.UTF_8)
        logger.lifecycle("Generated local plugin repository at: ${repoRoot.absolutePath}")
    }

    private fun readManifestFromJar(jarFile: File): String {
        ZipFile(jarFile).use { zip ->
            val entry = zip.getEntry("META-INF/manifest.json")
                ?: zip.getEntry("manifest.json")
                ?: error("No manifest.json found inside ${jarFile.absolutePath}")
            return zip.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readText() }
        }
    }

    private fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

tasks.register<BuildLocalPluginRepoTask>("buildLocalPluginRepo") {
    group = "plugin development"
    description = "Builds minimalExample and completeExample JARs and packages them into a local plugin repository under build/local-plugin-repo."

    minimalJarFiles.from(minimalExamplePluginJar)
    completeJarFiles.from(completeExamplePluginJar)
    val changelogFile = layout.projectDirectory.file("plugins/completeExample/changelog.md")
    if (changelogFile.asFile.exists()) {
        completeChangelog.set(changelogFile)
    }
    outputDir.set(layout.buildDirectory.dir("local-plugin-repo"))
}

val koverHtmlReportIndex = layout.buildDirectory.file("reports/kover/html/index.html")
val koverXmlReportFile = layout.buildDirectory.file("reports/kover/report.xml")

tasks.register("verifyAll") {
    group = "verification"
    description = "Runs all tests across every module, generates aggregated Kover HTML/XML reports, logs total coverage, and enforces the minimum coverage threshold."

    dependsOn(
        subprojects
            .filter { it.subprojects.isEmpty() }
            .map { "${it.path}:check" }
    )
    dependsOn(
        tasks.named("koverHtmlReport"),
        tasks.named("koverXmlReport"),
        tasks.named("koverLog"),
        tasks.named("koverVerify")
    )

    val htmlIndexProvider = koverHtmlReportIndex
    val xmlReportProvider = koverXmlReportFile
    val threshold = minTotalCoveragePercent

    doLast {
        logger.lifecycle("All module tests and Kover coverage verification (>= $threshold%) passed.")
        logger.lifecycle("HTML coverage report: ${htmlIndexProvider.get().asFile.absolutePath}")
        logger.lifecycle("XML coverage report:  ${xmlReportProvider.get().asFile.absolutePath}")
    }
}
