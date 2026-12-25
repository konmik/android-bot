import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.CompileUsingKotlinDaemon
import org.jetbrains.kotlin.gradle.tasks.KotlinCompilerExecutionStrategy

plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.kotlinSerialization)
    alias(libs.plugins.composeCompiler)
}

apply(from = rootProject.file("scripts/install/runtime.gradle"))
apply(from = rootProject.file("android-tooling/gradle/android.gradle"))

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_11
    }
}
tasks.withType<CompileUsingKotlinDaemon>().matching { name in setOf("compileDebugKotlin", "compileSlowKotlin") }.configureEach {
    compilerExecutionStrategy.set(KotlinCompilerExecutionStrategy.IN_PROCESS)
    inputs.property("kotlinCompilerExecutionStrategy", KotlinCompilerExecutionStrategy.IN_PROCESS)
    if (name == "compileSlowKotlin") mustRunAfter("compileDebugKotlin")
}

val fixtureRuntime by configurations.creating

dependencies {
    implementation(libs.koin.android)
    implementation(libs.koin.compose.viewmodel)
    fixtureRuntime(libs.kotlin.stdlib)
    androidTestImplementation(files(fixtureRuntime))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.compose.runtime)
    implementation(libs.compose.material.icons.core)
    implementation(libs.compose.ui)
    implementation(libs.coil.compose)
    implementation(libs.androidx.lifecycle.runtimeCompose)
    implementation(libs.markdown.renderer)
    implementation(libs.markdown.renderer.m3)
    implementation(libs.jsch)
    implementation(libs.libadb)
    implementation(libs.sun.security)
    implementation(libs.conscrypt)

    implementation(libs.androidx.activity.compose)
    implementation(libs.compose.material3)
    implementation(libs.compose.foundation)
    implementation(libs.androidx.lifecycle.viewmodelCompose)
    implementation(libs.androidx.lifecycle.viewmodelNavigation3)

    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.leakcanary.android)
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.intents)
    androidTestImplementation(libs.androidx.testExt.junit)
    androidTestImplementation(libs.kotlinx.serialization.json)
    androidTestImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.mockk.android)
    androidTestImplementation(libs.jacoco.core)
    androidTestImplementation(libs.androidx.test.runner)
    testImplementation(libs.kotlin.testJunit)
    testImplementation(libs.junit)
    testRuntimeOnly(project(":testTimeout"))
    testImplementation(libs.mockk.jvm)
    testImplementation(libs.robolectric)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.androidx.compose.ui.test.junit4)
}

android {
    sourceSets.getByName("test").kotlin.srcDir("src/testSupport/kotlin")
    sourceSets.getByName("androidTest").kotlin.srcDir("src/testSupport/kotlin")
    namespace = "com.zoffl.android.bot"
    compileSdk {
        version = release(libs.versions.android.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.android.compileSdkMinor.get().toInt()
        }
    }

    defaultConfig {
        applicationId = providers.gradleProperty("verificationApplicationId").getOrElse("com.zoffl.android.bot")
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        resValue("string", "app_name", rootProject.name)
        buildConfigField("String", "APP_NAME", "\"${rootProject.name}\"")
        versionCode = 3
        versionName = "1.0.2"
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            merges += "META-INF/DEPENDENCIES"
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
        buildConfig = true
        resValues = true
    }
}

configurations.matching { it.name.endsWith("UnitTestRuntimeClasspath") }.configureEach {
    exclude(group = "org.conscrypt", module = "conscrypt-android")
}

tasks.withType<Test>().configureEach {
    maxHeapSize = "2g"
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 3).coerceIn(1, 10)
    systemProperty("org.robolectric.packagesToNotAcquire", "io.mockk,com.zoffl.android.bot.util.Result")
    useJUnitPlatform {
        if (name == "testSlowUnitTest") includeTags("com.zoffl.android.bot.SlowTest")
        else excludeTags("com.zoffl.android.bot.SlowTest")
    }
}
