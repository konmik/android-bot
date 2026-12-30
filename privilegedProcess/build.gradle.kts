import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.CompileUsingKotlinDaemon
import org.jetbrains.kotlin.gradle.tasks.KotlinCompilerExecutionStrategy

plugins {
    alias(libs.plugins.androidLibrary)
}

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

dependencies {
    implementation(project(":shared"))
    implementation(libs.koin.core)
    implementation(libs.koin.android)
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)

    testImplementation(libs.kotlin.testJunit)
    testImplementation(libs.junit)
    testRuntimeOnly(project(":testTimeout"))
    testImplementation(libs.mockk.jvm)
    testImplementation(libs.robolectric)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.androidx.testExt.junit)
}

android {
    sourceSets.getByName("test").kotlin.srcDir("../shared/src/testSupport/kotlin")
    namespace = "com.zoffl.android.bot.privileged"
    compileSdk {
        version = release(libs.versions.android.compileSdk.get().toInt()) {
            minorApiLevel = libs.versions.android.compileSdkMinor.get().toInt()
        }
    }
    defaultConfig {
        minSdk = libs.versions.android.minSdk.get().toInt()
        consumerProguardFiles("consumer-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

tasks.withType<Test>().configureEach {
    maxHeapSize = "2g"
    systemProperty("org.robolectric.packagesToNotAcquire", "io.mockk,com.zoffl.android.bot.util.Result")
}
