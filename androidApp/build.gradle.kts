import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeCompiler)
}

apply(from = rootProject.file("scripts/install/runtime.gradle"))

val includeAccessibility = providers.gradleProperty("includeAccessibility").map(String::toBoolean).getOrElse(false)

tasks.matching { it.name == "connectedDebugAndroidTest" }.configureEach {
    mustRunAfter(":shared:connectedAndroidDeviceTest")
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_11
    }
}
dependencies {
    implementation(project(":shared"))

    implementation(libs.androidx.activity.compose)
    implementation(libs.compose.material3)
    implementation(libs.compose.foundation)
    implementation(libs.androidx.lifecycle.viewmodelCompose)

    implementation(libs.compose.uiToolingPreview)
    debugImplementation(libs.compose.uiTooling)
    debugImplementation("androidx.compose.ui:ui-test-manifest:1.12.1")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4:1.12.1")
    androidTestImplementation("androidx.test.espresso:espresso-intents:3.7.0")
    androidTestImplementation(libs.androidx.testExt.junit)
    androidTestImplementation(libs.kotlinx.serialization.json)
    androidTestImplementation("com.github.mwiede:jsch:2.28.8")
    androidTestImplementation("org.jacoco:org.jacoco.core:${libs.versions.jacoco.get()}")
}

android {
    namespace = "com.zoffl.mybot"
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    defaultConfig {
        applicationId = providers.gradleProperty("verificationApplicationId").getOrElse("com.zoffl.mybot")
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        versionCode = 1
        versionName = "1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
    buildTypes {
        debug {
            enableAndroidTestCoverage = true
            enableUnitTestCoverage = true
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    if (includeAccessibility) {
        sourceSets.getByName("main").res.srcDir("src/accessibility/res")
        sourceSets.getByName("debug").manifest.srcFile("src/accessibility/AndroidManifest.xml")
        sourceSets.getByName("release").manifest.srcFile("src/accessibility/AndroidManifest.xml")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
    }
    testCoverage {
        jacocoVersion = libs.versions.jacoco.get()
    }
}
