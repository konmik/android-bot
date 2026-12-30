import org.gradle.testing.jacoco.plugins.JacocoTaskExtension

plugins {
    jacoco
    // this is necessary to avoid the plugins to be loaded multiple times
    // in each subproject's classloader
    alias(libs.plugins.androidApplication) apply false
    alias(libs.plugins.androidLibrary) apply false
    alias(libs.plugins.androidAssetPack) apply false
    alias(libs.plugins.composeCompiler) apply false
    alias(libs.plugins.kotlinSerialization) apply false
    alias(libs.plugins.koin.compiler) apply false
    alias(libs.plugins.googleServices) apply false
    alias(libs.plugins.firebaseCrashlytics) apply false
}

jacoco {
    toolVersion = libs.versions.jacoco.get()
}

val localTestTimeoutSeconds = 60
val localTestTimeoutMillis = localTestTimeoutSeconds * 1000
extra["localTestTimeoutSeconds"] = localTestTimeoutSeconds

subprojects {
    tasks.withType<Test>().configureEach {
        useJUnitPlatform()
        systemProperty("localTestTimeoutMillis", localTestTimeoutMillis)
    }
}

gradle.projectsEvaluated {
    subprojects.filter {
        it.pluginManager.hasPlugin("com.android.application") || it.pluginManager.hasPlugin("com.android.library")
    }.forEach { module ->
        module.tasks.withType<Test>().configureEach {
            jvmArgs("-XX:TieredStopAtLevel=1", "-XX:ActiveProcessorCount=3")
            classpath = classpath.filter { it.extension == "jar" } + classpath.filter { it.extension != "jar" }
            extensions.configure<JacocoTaskExtension> {
                includes = listOf("com.zoffl.android.bot.*")
            }
        }
    }
}

apply(from = rootProject.file("android-tooling/gradle/quality.gradle"))

val checkRuntimeTests = tasks.register<Exec>("checkRuntimeTests") {
    group = "verification"
    description = "Runs the runtime tests."
    workingDir(rootDir)
    environment("LOCAL_TEST_TIMEOUT_MS", localTestTimeoutMillis)
    commandLine(listOf("node", "--import=./tests/runtime/timeout.mjs", "--test") + fileTree("tests/runtime") {
        include("*.test.mjs")
    }.files.sortedBy { it.name }.map { it.absolutePath })
}

tasks.register("testLocal") {
    group = "verification"
    description = "Runs local unit and runtime tests."
    dependsOn(":shared:testDebugUnitTest", ":privilegedProcess:testDebugUnitTest", ":androidApp:testDebugUnitTest", ":coverageCompatibility:test")
    dependsOn(checkRuntimeTests, ":checkStrategyTests")
}

tasks.named("check") {
    dependsOn(checkRuntimeTests)
}
