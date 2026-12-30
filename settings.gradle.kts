rootProject.name = "Ultimate Android Bot"

pluginManagement {
    repositories {
        google {
            mavenContent {
                includeGroupByRegex("androidx(\\..*)?")
                includeGroupByRegex("com\\.android(\\..*)?")
                includeGroupByRegex("com\\.google(\\..*)?")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    @Suppress("UnstableApiUsage")
    repositories {
        maven("https://jitpack.io") {
            content { includeGroupByRegex("com\\.github\\.MuntashirAkon(\\..*)?") }
        }
        google {
            mavenContent {
                includeGroupByRegex("androidx(\\..*)?")
                includeGroupByRegex("com\\.android(\\..*)?")
                includeGroupByRegex("com\\.google(\\..*)?")
            }
        }
        mavenCentral()
    }
}

include(":shared")
include(":privilegedProcess")
include(":androidApp")
include(":runtimeAssets")
include(":coverageCompatibility")
project(":coverageCompatibility").projectDir = file("android-tooling/coverage-compatibility")
include(":testTimeout")
project(":testTimeout").projectDir = file("android-tooling/test-timeout")

apply(from = file("android-tooling/gradle/settings.gradle"))
