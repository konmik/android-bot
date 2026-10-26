import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.kotlinSerialization)
    alias(libs.plugins.androidMultiplatformLibrary)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

val includeAccessibility = providers.gradleProperty("includeAccessibility").map(String::toBoolean).getOrElse(false)

kotlin {
    
    android {
       namespace = "com.zoffl.mybot.shared"
       compileSdk = libs.versions.android.compileSdk.get().toInt()
       minSdk = libs.versions.android.minSdk.get().toInt()
    
       compilerOptions {
           jvmTarget = JvmTarget.JVM_11
       }
       androidResources {
           enable = true
       }
       packaging {
           resources.merges += "META-INF/DEPENDENCIES"
       }
       withHostTest {
           isIncludeAndroidResources = true
           enableCoverage = true
       }
       withDeviceTestBuilder {
           sourceSetTreeName = "test"
       }.configure {
           instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
           enableCoverage = true
       }
       testCoverage {
           jacocoVersion = libs.versions.jacoco.get()
       }
    }
    
    sourceSets {
        if (includeAccessibility) androidMain { kotlin.srcDir("src/accessibility/kotlin") }
        androidMain.dependencies {
            implementation(libs.androidx.activity.compose)
            implementation(libs.androidx.core.ktx)
            implementation(libs.compose.uiToolingPreview)
            implementation(libs.compose.uiTooling)
            implementation("com.github.mwiede:jsch:2.28.8")
            implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
            implementation("com.github.MuntashirAkon:sun-security-android:1.1")
            implementation("org.conscrypt:conscrypt-android:2.5.3")
        }
        getByName("androidDeviceTest").dependencies {
            implementation(libs.androidx.testExt.junit)
            implementation("androidx.test:runner:1.7.0")
            implementation("org.apache.sshd:sshd-sftp:2.16.0")
        }
        commonMain.dependencies {
            implementation(libs.androidx.navigation3.ui)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.material3)
            implementation(libs.compose.material.icons.core)
            implementation(libs.markdown.renderer)
            implementation(libs.markdown.renderer.m3)
            implementation(libs.compose.ui)
            implementation(libs.compose.components.resources)
            implementation(libs.compose.uiToolingPreview)
            implementation(libs.androidx.lifecycle.viewmodelCompose)
            implementation(libs.androidx.lifecycle.runtimeCompose)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
        }
    }
}

configurations.configureEach {
    if (name == "androidJacocoAnt") {
        resolutionStrategy.force("org.jacoco:org.jacoco.ant:${libs.versions.jacoco.get()}")
    }
}

dependencies {
    androidRuntimeClasspath(libs.compose.uiTooling)
}
