import org.gradle.api.tasks.application.CreateStartScripts

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.buildkonfig)
    alias(libs.plugins.kover)
    application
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
    applicationDefaultJvmArgs = listOf("--enable-native-access=ALL-UNNAMED")
}

val createPtkStartScripts = tasks.register<CreateStartScripts>("createPtkStartScripts") {
    description = "Creates the short 'ptk' CLI alias launcher scripts alongside 'plugin-toolkit'."
    applicationName = "ptk"
    mainClass.set(application.mainClass)
    defaultJvmOpts = application.applicationDefaultJvmArgs
    classpath = tasks.named<CreateStartScripts>("startScripts").get().classpath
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
