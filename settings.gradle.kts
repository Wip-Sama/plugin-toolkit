rootProject.name = "plugintoolkit"
enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

pluginManagement {
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        mavenCentral()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

// Shared modules
include(":shared:core")
include(":shared:logic")
include(":shared:control")
include(":shared:gui")

// API
include(":plugin-api")
include(":plugin-ksp")

// Applications
include(":apps:desktopApp")
include(":apps:cliApp")
include(":apps:standaloneRunner")

// Plugin examples
include(":plugins:minimalExample")
include(":plugins:completeExample")
