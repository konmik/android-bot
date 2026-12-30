import com.google.firebase.crashlytics.buildtools.gradle.CrashlyticsExtension
import com.google.gms.googleservices.GoogleServicesPlugin
import com.google.gms.googleservices.GoogleServicesTask
import java.io.File
import java.io.StringReader
import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.CompileUsingKotlinDaemon
import org.jetbrains.kotlin.gradle.tasks.KotlinCompilerExecutionStrategy

plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.kotlinSerialization)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.googleServices)
    alias(libs.plugins.firebaseCrashlytics)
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
    implementation(project(":shared"))
    implementation(project(":privilegedProcess"))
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
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.crashlytics)
    implementation(libs.firebase.analytics)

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
    testImplementation(libs.androidx.espresso.intents)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.androidx.compose.ui.test.junit4)
}

val defaultApplicationId = "com.zoffl.android.bot"
val resolvedApplicationId = providers.gradleProperty("verificationApplicationId").getOrElse(defaultApplicationId)
val localProperties = providers.fileContents(rootProject.layout.projectDirectory.file("local.properties"))
    .asText
    .map { text -> Properties().apply { load(StringReader(text)) } }

fun resolveLocalSetting(propertyName: String, envName: String): String? =
    providers.gradleProperty(propertyName).orNull?.trim()?.takeIf(String::isNotEmpty)
        ?: providers.environmentVariable(envName).orNull?.trim()?.takeIf(String::isNotEmpty)
        ?: localProperties.orNull?.getProperty(propertyName)?.trim()?.takeIf(String::isNotEmpty)

val configuredGoogleServicesPath = resolveLocalSetting("googleServicesFile", "GOOGLE_SERVICES_JSON")
val activeGoogleServicesFile = configuredGoogleServicesPath
    ?.takeIf { resolvedApplicationId == defaultApplicationId }
    ?.let(::File)
val releaseKeystoreFile = resolveLocalSetting("releaseKeystoreFile", "RELEASE_KEYSTORE_FILE")?.let(::File)?.takeIf(File::isFile)
val releaseKeystorePasswordFile = resolveLocalSetting("releaseKeystorePasswordFile", "RELEASE_KEYSTORE_PASSWORD_FILE")?.let(::File)?.takeIf(File::isFile)
val releaseKeyAlias = resolveLocalSetting("releaseKeyAlias", "RELEASE_KEY_ALIAS") ?: "release"
val crashlyticsCollectionOverride = providers.gradleProperty("crashlyticsCollectionEnabled")
    .map { it.toBooleanStrict() }
    .orNull
val analyticsCollectionOverride = providers.gradleProperty("analyticsCollectionEnabled")
    .map { it.toBooleanStrict() }
    .orNull

android {
    sourceSets.getByName("test").kotlin.srcDir("src/testSupport/kotlin")
    sourceSets.getByName("test").kotlin.srcDir("../shared/src/testSupport/kotlin")
    sourceSets.getByName("androidTest").kotlin.srcDir("src/testSupport/kotlin")
    sourceSets.getByName("androidTest").kotlin.srcDir("../shared/src/testSupport/kotlin")
    namespace = "com.zoffl.android.bot"
    assetPacks += listOf(":runtimeAssets")
    compileSdk {
        version = release(libs.versions.android.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.android.compileSdkMinor.get().toInt()
        }
    }

    defaultConfig {
        applicationId = resolvedApplicationId
        manifestPlaceholders["crashlyticsCollectionEnabled"] = activeGoogleServicesFile != null && (crashlyticsCollectionOverride ?: false)
        manifestPlaceholders["analyticsCollectionEnabled"] = activeGoogleServicesFile != null && (analyticsCollectionOverride ?: false)
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        val selectedReleaseAbi = providers.gradleProperty("githubReleaseAbi").orNull?.trim()?.takeIf(String::isNotEmpty)
        ndk {
            abiFilters += if (selectedReleaseAbi != null) listOf(selectedReleaseAbi) else listOf("arm64-v8a", "x86_64")
        }
        resValue("string", "app_name", rootProject.name)
        buildConfigField("String", "APP_NAME", "\"${rootProject.name}\"")
        versionCode = 4
        versionName = "1.0.3"
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            merges += "META-INF/DEPENDENCIES"
        }
    }
    signingConfigs {
        if (releaseKeystoreFile != null && releaseKeystorePasswordFile != null) {
            val password = releaseKeystorePasswordFile.readText().trim()
            create("release") {
                storeFile = releaseKeystoreFile
                storePassword = password
                keyAlias = releaseKeyAlias
                keyPassword = password
            }
        }
    }
    buildTypes {
        debug {
            configure<CrashlyticsExtension> {
                mappingFileUploadEnabled = false
            }
        }
        getByName("slow") {
            configure<CrashlyticsExtension> {
                mappingFileUploadEnabled = false
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfigs.findByName("release")?.let { signingConfig = it }
            manifestPlaceholders["crashlyticsCollectionEnabled"] = activeGoogleServicesFile != null && (crashlyticsCollectionOverride ?: true)
            manifestPlaceholders["analyticsCollectionEnabled"] = activeGoogleServicesFile != null && (analyticsCollectionOverride ?: true)
            configure<CrashlyticsExtension> {
                mappingFileUploadEnabled = activeGoogleServicesFile != null
            }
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

afterEvaluate {
    tasks.withType<GoogleServicesTask>().configureEach {
        if (activeGoogleServicesFile != null) {
            googleServicesJsonFiles.set(listOf(activeGoogleServicesFile))
            missingGoogleServicesStrategy.set(GoogleServicesPlugin.MissingGoogleServicesStrategy.ERROR)
        } else {
            googleServicesJsonFiles.set(emptyList())
            missingGoogleServicesStrategy.set(GoogleServicesPlugin.MissingGoogleServicesStrategy.IGNORE)
        }
    }
}

configurations.matching { it.name.endsWith("UnitTestRuntimeClasspath") }.configureEach {
    exclude(group = "org.conscrypt", module = "conscrypt-android")
}

tasks.withType<Test>().configureEach {
    maxHeapSize = "2g"
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 16)
    systemProperty("org.robolectric.packagesToNotAcquire", "io.mockk,com.zoffl.android.bot.util.Result")
    useJUnitPlatform {
        if (name == "testSlowUnitTest") includeTags("com.zoffl.android.bot.SlowTest")
        else excludeTags("com.zoffl.android.bot.SlowTest")
    }
}
