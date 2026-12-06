import com.android.build.api.variant.HasUnitTestBuilder
import groovy.json.JsonSlurper
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.specs.Spec
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.TaskAction
import org.gradle.testing.jacoco.plugins.JacocoTaskExtension
import org.gradle.testing.jacoco.tasks.JacocoReport

plugins {
    jacoco
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.kotlinSerialization)
}

jacoco {
    toolVersion = libs.versions.jacoco.get()
}

apply(from = rootProject.file("constants.gradle"))
val rewritePiRpcTimeoutSeconds = extra["rewritePiRpcTimeoutSeconds"] as Int
val rewriteChatSessionIdleTimeoutSeconds = extra["rewriteChatSessionIdleTimeoutSeconds"] as Int
val rewritePiProcessInactivityTimeoutSeconds = extra["rewritePiProcessInactivityTimeoutSeconds"] as Int

val runtimeDirectory = layout.buildDirectory.dir("generated/environment")
val runtimeAssets = runtimeDirectory.map { it.dir("assets") }
val runtimeLibraries = runtimeDirectory.map { it.dir("jniLibs") }
val runtimeManifest = rootProject.layout.buildDirectory.file("dependencies/environment.json")
val repository = rootProject.layout.projectDirectory
val installScripts = repository.dir("scripts/install")
val checkScripts = repository.dir("scripts/checks")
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
    commandLine("python", checkScripts.file("check_source_names.py").asFile, "--root", moduleRoot.asFile)
}

val checkDataClasses = tasks.register<Exec>("checkDataClasses") {
    group = "verification"
    description = "Requires Kotlin data classes to contain only primary-constructor data fields."
    workingDir(rootDir)
    commandLine(
        "python",
        "android-tooling/checks/check_data_classes.py",
        "--root",
        rootDir.absolutePath,
        "--module",
        rootProject.relativePath(projectDir),
    )
}

val checkComponentArchitecture = tasks.register<Exec>("checkComponentArchitecture") {
    group = "verification"
    description = "Checks coroutine result types, IO dispatcher access, and typed JSON serialization in Android source."
    val moduleRoot = layout.projectDirectory
    commandLine("python", checkScripts.file("check_component_architecture.py").asFile, "--root", moduleRoot.asFile)
}

val checkCrapTests = tasks.register<Exec>("checkCrapTests") {
    group = "verification"
    description = "Runs the CRAP checker unit tests."
    inputs.file(checkScripts.file("check_crap.py"))
    inputs.file(checkScripts.file("test_crap.py"))
    workingDir(checkScripts.asFile)
    commandLine("python", "-m", "unittest", "discover", "-s", ".", "-p", "test_*.py", "-q")
}

tasks.matching { it.name == "check" || it.name.startsWith("lint") }.configureEach {
    dependsOn(checkSourceNames, checkDataClasses, checkComponentArchitecture, checkCrapTests)
}

extra["sourceCheckModule"] = rootProject.relativePath(projectDir)
apply(from = rootProject.file("android-tooling/gradle/source-checks.gradle"))

val sourceCheckTasks = extra["sourceCheckTasks"] as List<*>

tasks.register("checkAll") {
    group = "verification"
    description = "Runs the rewrite app's source checks, inspections, lint, tests, and coverage CRAP check."
    dependsOn(sourceCheckTasks)
    dependsOn(
        "check",
        "lintRelease",
        "connectedDebugAndroidTest",
        "checkCrap",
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
        buildConfigField("int", "CHAT_SESSION_IDLE_TIMEOUT_SECONDS", rewriteChatSessionIdleTimeoutSeconds.toString())
        buildConfigField("int", "PI_PROCESS_INACTIVITY_TIMEOUT_SECONDS", rewritePiProcessInactivityTimeoutSeconds.toString())
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        debug {
            enableAndroidTestCoverage = true
            enableUnitTestCoverage = true
        }
        release {
            enableUnitTestCoverage = true
        }
    }

    buildFeatures {
        buildConfig = true
        compose = true
        resValues = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    testCoverage {
        jacocoVersion = libs.versions.jacoco.get()
    }
}

tasks.withType<Test>().configureEach {
    maxHeapSize = "2g"
    systemProperty("org.robolectric.packagesToNotAcquire", "io.mockk,com.zoffl.mybot.app.util.Result")
    jvmArgs(
        "--add-opens=java.base/java.lang=ALL-UNNAMED",
        "--add-opens=java.base/java.util=ALL-UNNAMED",
        "--add-opens=java.base/java.io=ALL-UNNAMED",
        "--add-opens=java.base/java.nio.file=ALL-UNNAMED",
        "--add-opens=java.base/java.net=ALL-UNNAMED",
        "--add-opens=java.base/java.security=ALL-UNNAMED",
        "--add-opens=java.base/java.text=ALL-UNNAMED",
        "--add-opens=java.base/jdk.internal.access=ALL-UNNAMED",
        "--add-opens=java.desktop/java.awt.font=ALL-UNNAMED",
        "--add-opens=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED",
    )
    extensions.configure(JacocoTaskExtension::class.java) {
        isIncludeNoLocationClasses = true
        excludes = (excludes ?: emptyList()) + "jdk.internal.*"
    }
}

val coverageCoreName = "org.jacoco.core-${libs.versions.jacoco.get()}.jar"
val patchedJacocoCore = rootProject.layout.projectDirectory
    .file("android-tooling/coverage-compatibility/build/libs/jacoco-core-compose-compatibility.jar")
val coverageSources = files("src/main/kotlin", "src/main/java")
val coverageClasses = fileTree(layout.buildDirectory.dir("intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes")) {
    include("com/zoffl/mybot/app/**")
    exclude("**/R.class", "**/R$*.class", "**/BuildConfig.class")
}
val debugUnitTestCoverageData = fileTree(layout.buildDirectory.dir("outputs/unit_test_code_coverage/debugUnitTest")) {
    include("**/*.exec")
}
val instrumentedTestSources = fileTree("src/androidTest") {
    include("**/*.kt", "**/*.java")
}
val androidTestCoverageData = fileTree(layout.buildDirectory.dir("outputs/code_coverage")) {
    include("**/*.ec")
}
val coverageExecutionData = files(
    fileTree(layout.buildDirectory.dir("outputs/unit_test_code_coverage")) { include("**/*.exec") },
    androidTestCoverageData,
)
val coverageXmlReport = layout.buildDirectory.file("reports/jacoco/coverage/coverage.xml")
val coverageHtmlReport = layout.buildDirectory.dir("reports/jacoco/coverage/html")

val checkCoverageData = tasks.register<CheckCoverageDataTask>("checkCoverageData") {
    group = "verification"
    description = "Verifies collected coverage data files before generating coverage reports."
    mustRunAfter("testDebugUnitTest", "testReleaseUnitTest", "connectedDebugAndroidTest")
    unitTestCoverage.from(debugUnitTestCoverageData)
    androidTestSources.from(instrumentedTestSources)
    androidTestCoverage.from(androidTestCoverageData)
    allCoverage.from(coverageExecutionData)
}

val coverageReportFromResults = tasks.register<JacocoReport>("coverageReportFromResults") {
    group = "verification"
    description = "Generates combined coverage reports from completed test suites."
    dependsOn("compileDebugKotlin", ":coverageCompatibility:patchedJacocoCore", checkCoverageData)
    mustRunAfter("testDebugUnitTest", "testReleaseUnitTest", "connectedDebugAndroidTest")
    jacocoClasspath = files(configurations.getByName("jacocoAnt").filter(ExcludeJar(coverageCoreName)), patchedJacocoCore)
    sourceDirectories.setFrom(coverageSources)
    classDirectories.setFrom(coverageClasses)
    executionData.setFrom(coverageExecutionData)
    reports {
        html.required.set(true)
        html.outputLocation.set(coverageHtmlReport)
        xml.required.set(true)
        xml.outputLocation.set(coverageXmlReport)
    }
}

val coverageReport = tasks.register("coverageReport") {
    group = "verification"
    description = "Runs unit tests and generates coverage reports."
    dependsOn("testDebugUnitTest", coverageReportFromResults)
}

val checkCrap = tasks.register<Exec>("checkCrap") {
    group = "verification"
    description = "Fails when method CRAP exceeds 6 for Kotlin or 8 for Compose."
    dependsOn(coverageReport)
    val script = checkScripts.file("check_crap.py")
    inputs.file(script)
    inputs.file(coverageXmlReport)
    commandLine(
        "python",
        script.asFile,
        "--report",
        coverageXmlReport.get().asFile,
        "--kotlin-max",
        "6",
        "--compose-max",
        "8",
    )
}

tasks.matching { it.name == "check" }.configureEach {
    dependsOn(checkCrap)
}

androidComponents {
    beforeVariants(selector().withBuildType("release")) { variant ->
        val unitTests: HasUnitTestBuilder = variant
        unitTests.enableUnitTest = true
    }
}

dependencies {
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
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.mockk.jvm)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.compose.ui.test.junit4)
}

private class ExcludeJar(private val excludedName: String) : Spec<File> {
    override fun isSatisfiedBy(element: File): Boolean = element.name != excludedName
}

abstract class CheckCoverageDataTask : DefaultTask() {
    @get:InputFiles
    abstract val unitTestCoverage: ConfigurableFileCollection

    @get:InputFiles
    abstract val androidTestSources: ConfigurableFileCollection

    @get:InputFiles
    abstract val androidTestCoverage: ConfigurableFileCollection

    @get:InputFiles
    abstract val allCoverage: ConfigurableFileCollection

    @TaskAction
    fun verify() {
        if (!unitTestCoverage.files.any { it.isFile && it.length() > 0 }) {
            throw GradleException("Missing rewrite unit test coverage data. Run coverageReport to collect it.")
        }
        if (!androidTestSources.isEmpty && !androidTestCoverage.files.any { it.isFile && it.length() > 0 }) {
            throw GradleException("Missing rewrite Android test coverage data. Run connectedDebugAndroidTest to collect it.")
        }
        val invalid = allCoverage.files.filter { file ->
            file.isFile && file.length() > 0L && !hasJacocoHeader(file)
        }
        if (invalid.isNotEmpty()) {
            throw GradleException("Invalid JaCoCo coverage data: ${invalid.joinToString(", ")}")
        }
    }

    private fun hasJacocoHeader(file: File): Boolean = file.inputStream().use {
        it.read() == 1 && it.read() == 192 && it.read() == 192
    }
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
