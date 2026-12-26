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
            implementation(libs.kotlinx.serialization.json)
            api(libs.kotlinx.coroutines.core)
            implementation(project.dependencies.platform(libs.koin.bom))
            implementation(libs.koin.core)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }
        jvmMain.dependencies {

            // Processor dependencies
            implementation(libs.ksp.api)
            implementation(libs.kotlinpoet)
            implementation(libs.kotlinpoet.ksp)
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

dokka {
    dokkaSourceSets.configureEach {
        includes.from(
            project.rootProject.file("docs/PluginDevelopment.md"),
            project.rootProject.file("docs/Generators.md"),
            project.rootProject.file("docs/SemanticTypes.md"),
            project.rootProject.file("docs/PluginMigrations.md"),
            project.rootProject.file("docs/plugin_security_and_signing_guide.md"),
            project.rootProject.file("docs/PluginRepositories.md"),
            project.rootProject.file("docs/FlowEditor.md")
        )
    }
}
