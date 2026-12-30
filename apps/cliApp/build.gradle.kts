import org.gradle.api.JavaVersion
import org.gradle.api.tasks.application.CreateStartScripts
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.buildkonfig)
    alias(libs.plugins.kover)
    application
}

val jvmToolchainVersion = 21

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

kotlin {
    jvmToolchain(jvmToolchainVersion)
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
    }
}

dependencies {
    implementation(project(":shared:core"))
    implementation(project(":shared:logic"))
    implementation(project(":shared:control"))
    implementation(project(":plugin-api"))
    implementation(libs.clikt)
    implementation(libs.mordant)
    implementation(libs.slf4j.simple)
    implementation(libs.kermit)
    implementation(project.dependencies.platform(libs.koin.bom))
    implementation(libs.koin.core)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.io.core)

    testImplementation(libs.kotlin.test)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.mockk)
    testImplementation(libs.turbine)
}

buildkonfig {
    packageName = "org.wip.plugintoolkit.cli"
    objectName = "CliAppConfig"

    defaultConfigs {
        buildConfigField(
            com.codingfeline.buildkonfig.compiler.FieldSpec.Type.STRING,
            "VERSION",
            libs.versions.app.get()
        )
    }
}

application {
    applicationName = "plugin-toolkit"
    mainClass.set("org.wip.plugintoolkit.cli.MainKt")
    // Note: CLI targets JDK 21 where JNA/JNI do not require --enable-native-access=ALL-UNNAMED;
    // omitting it avoids granting blanket native FFM access to all unnamed classpath/plugin code (SEC-03 / P0-3).
    applicationDefaultJvmArgs = emptyList()
}

val createPtkStartScripts = tasks.register<CreateStartScripts>("createPtkStartScripts") {
    description = "Creates the short 'ptk' CLI alias launcher scripts alongside 'plugin-toolkit'."
    applicationName = "ptk"
    mainClass.set(application.mainClass)
    defaultJvmOpts = application.applicationDefaultJvmArgs
    classpath = files(tasks.named<CreateStartScripts>("startScripts").map { it.classpath })
    outputDir = layout.buildDirectory.dir("scriptsPtk").get().asFile
}

distributions {
    main {
        contents {
            into("bin") {
                from(createPtkStartScripts)
            }
        }
    }
}

tasks.named("installDist") {
    dependsOn(createPtkStartScripts)
}
