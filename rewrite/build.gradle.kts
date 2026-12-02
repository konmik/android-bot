import com.android.build.api.variant.HasUnitTestBuilder
import groovy.json.JsonSlurper

plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.kotlinSerialization)
}

apply(from = rootProject.file("constants.gradle"))
val rewritePiRpcTimeoutSeconds = extra["rewritePiRpcTimeoutSeconds"] as Int
val rewritePiStartupTimeoutSeconds = extra["rewritePiStartupTimeoutSeconds"] as Int

val runtimeDirectory = layout.buildDirectory.dir("generated/environment")
val runtimeAssets = runtimeDirectory.map { it.dir("assets") }
val runtimeLibraries = runtimeDirectory.map { it.dir("jniLibs") }
val runtimeManifest = rootProject.layout.buildDirectory.file("dependencies/environment.json")
val repository = rootProject.layout.projectDirectory
val installScripts = repository.dir("scripts/install")
val piHostScript = layout.projectDirectory.file("src/main/runtime/pi-host.mjs")
val appName = rootProject.name
val runtimeDependencies = providers.fileContents(runtimeManifest).asText
    .map(RuntimeDependencyFiles(repository))
    .orElse(emptyList())

val prepareEnvironment = tasks.register<Exec>("prepareEnvironment") {
    commandLine(
        "python",
        installScripts.file("prepare_environment.py").asFile,
        "--app-name", appName,
        "--output", runtimeDirectory.get().asFile,
        "--runtime-entry", piHostScript.asFile,
    )

    inputs.property("appName", appName)
    inputs.file(piHostScript)
    inputs.files(installScripts.asFileTree.matching {
        include(
            "prepare_environment.py",
            "environment_inputs.py",
            "acquire_environment.py",
            "bundle_runtime.mjs",
            "environment.json",
            "dependencies/*.json",
            "dependencies/*.yaml",
        )
    })
    inputs.file(runtimeManifest).optional()
    inputs.files(runtimeDependencies)
    inputs.dir(repository.dir("scripts/runtime/environment"))
    inputs.dir(repository.dir("agent"))

    outputs.dir(runtimeAssets)
    outputs.dir(runtimeLibraries)
}

tasks.named("preBuild") {
    dependsOn(prepareEnvironment)
}

val debugModelAssets = layout.buildDirectory.dir("generated/configuration/debug/assets")
val debugModelConfiguration = debugModelAssets.map { it.file("runtime/model.json") }
val prepareDebugModelConfiguration = tasks.register<Exec>("prepareDebugModelConfiguration") {
    val script = installScripts.file("prepare_config.py")
    commandLine("python", script.asFile, "debug", "--output", debugModelConfiguration.get().asFile)
    inputs.file(script)
    inputs.file(repository.file(".env"))
    outputs.file(debugModelConfiguration)
}

tasks.matching { it.name == "preDebugBuild" }.configureEach {
    dependsOn(prepareDebugModelConfiguration)
}

val checkSourceNames = tasks.register<Exec>("checkSourceNames") {
    group = "verification"
    description = "Rejects the temporary module name in Android source."
    val moduleRoot = layout.projectDirectory
    commandLine("python", moduleRoot.file("check_source_names.py").asFile, "--root", moduleRoot.asFile)
}

val sourceCheckCompiler = configurations.create("sourceCheckCompiler") {
    isCanBeConsumed = false
}

val checkDataClassOverrides = tasks.register<JavaExec>("checkDataClassOverrides") {
    group = "verification"
    description = "Rejects override declarations in Kotlin data classes."
    val moduleRoot = layout.projectDirectory
    val checker = moduleRoot.file("checks/CheckDataClassOverrides.java")
    inputs.file(checker)
    inputs.dir(moduleRoot.dir("src"))
    classpath = sourceCheckCompiler
    mainClass.set(checker.asFile.absolutePath)
    args(moduleRoot.asFile)
}

val checkComponentArchitecture = tasks.register<Exec>("checkComponentArchitecture") {
    group = "verification"
    description = "Checks coroutine result types, IO dispatcher access, and typed JSON serialization in Android source."
    dependsOn(checkDataClassOverrides)
    val moduleRoot = layout.projectDirectory
    commandLine("python", moduleRoot.file("check_component_architecture.py").asFile, "--root", moduleRoot.asFile)
}

tasks.matching { it.name == "check" || it.name.startsWith("lint") }.configureEach {
    dependsOn(checkSourceNames, checkComponentArchitecture)
}

extra["sourceCheckModule"] = rootProject.relativePath(projectDir)
apply(from = rootProject.file("android-tooling/gradle/source-checks.gradle"))

val sourceCheckTasks = extra["sourceCheckTasks"] as List<*>

tasks.register("checkAll") {
    group = "verification"
    description = "Runs the rewrite app's source checks, inspections, lint, and tests."
    dependsOn(sourceCheckTasks)
    dependsOn(
        "check",
        "lintRelease",
        "connectedDebugAndroidTest",
    )
}

android {
    sourceSets.getByName("main") {
        assets.directories.add(runtimeAssets.get().asFile.absolutePath)
        jniLibs.directories.add(runtimeLibraries.get().asFile.absolutePath)
    }
    sourceSets.getByName("debug") {
        assets.directories.add(debugModelAssets.get().asFile.absolutePath)
    }

    packaging.jniLibs {
        useLegacyPackaging = true
        keepDebugSymbols += "**/*.so"
    }

    namespace = "com.zoffl.mybot.app"
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "com.zoffl.mybot.rewrite"
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        resValue("string", "app_name", rootProject.name)
        buildConfigField("int", "PI_RPC_TIMEOUT_SECONDS", rewritePiRpcTimeoutSeconds.toString())
        buildConfigField("int", "PI_STARTUP_TIMEOUT_SECONDS", rewritePiStartupTimeoutSeconds.toString())
        versionCode = 1
        versionName = "0.1.0"
    }

    buildFeatures {
        buildConfig = true
        compose = true
        resValues = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

androidComponents {
    beforeVariants(selector().withBuildType("release")) { variant ->
        val unitTests: HasUnitTestBuilder = variant
        unitTests.enableUnitTest = true
    }
}

dependencies {
    add(sourceCheckCompiler.name, "org.jetbrains.kotlin:kotlin-compiler-embeddable:${libs.versions.kotlin.get()}")
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.androidx.lifecycle.runtimeCompose)
    implementation(libs.androidx.lifecycle.viewmodelNavigation3)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.koin.android)
    implementation(libs.koin.compose.viewmodel)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.mockk.jvm)
}

private class RuntimeDependencyFiles(private val repository: Directory) : Transformer<List<File>, String> {
    override fun transform(manifest: String): List<File> =
        paths(JsonSlurper().parseText(manifest)).map { repository.file(it).asFile }.toList()

    private fun paths(value: Any?): Sequence<String> = when (value) {
        is Map<*, *> -> {
            val path = value["path"]
            if (path is String && value["sha256"] is String) sequenceOf(path)
            else value.values.asSequence().flatMap(::paths)
        }
        is List<*> -> value.asSequence().flatMap(::paths)
        else -> emptySequence()
    }
}
