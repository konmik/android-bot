import org.gradle.testing.jacoco.tasks.JacocoCoverageVerification
import org.gradle.testing.jacoco.tasks.JacocoReport

plugins {
    jacoco
    // this is necessary to avoid the plugins to be loaded multiple times
    // in each subproject's classloader
    alias(libs.plugins.androidApplication) apply false
    alias(libs.plugins.composeCompiler) apply false
    alias(libs.plugins.kotlinSerialization) apply false
    alias(libs.plugins.koin.compiler) apply false
}

jacoco {
    toolVersion = libs.versions.jacoco.get()
}

val checkKoinRegistrations = tasks.register<Exec>("checkKoinRegistrations") {
    group = "verification"
    description = "Requires function references for Koin singleton registrations."
    workingDir(rootDir)
    commandLine("python", "scripts/check_koin.py")
}

val checkInspections = tasks.register<Exec>("checkInspections") {
    group = "verification"
    description = "Runs Android Studio inspections in Qodana."
    workingDir(rootDir)
    commandLine("python", "scripts/check_inspections.py")
}

val checkScreenBoundaries = tasks.register<Exec>("checkScreenBoundaries") {
    group = "verification"
    description = "Keeps screen state and operations in their owning screen."
    workingDir(rootDir)
    commandLine("python", "scripts/check_screen_boundaries.py")
}

val checkComposition = tasks.register<Exec>("checkComposition") {
    group = "verification"
    description = "Requires final or sealed project classes and composition instead of open class inheritance."
    workingDir(rootDir)
    commandLine("python", "scripts/check_composition.py")
}

val checkDependencyInjection = tasks.register<Exec>("checkDependencyInjection") {
    group = "verification"
    description = "Requires constructor injection and Compose default parameter dependency access."
    workingDir(rootDir)
    commandLine("python", "scripts/check_dependency_injection.py")
}

val checkViewModels = tasks.register<Exec>("checkViewModels") {
    group = "verification"
    description = "Requires Koin ViewModel declarations and lifecycle resolution."
    workingDir(rootDir)
    commandLine("python", "scripts/check_viewmodels.py")
}

val checkVisibility = tasks.register<Exec>("checkVisibility") {
    group = "verification"
    description = "Rejects internal Kotlin visibility in this single-module app."
    workingDir(rootDir)
    commandLine("python", "scripts/check_visibility.py")
}

val checkFullyQualifiedNames = tasks.register<Exec>("checkFullyQualifiedNames") {
    group = "verification"
    description = "Requires imports instead of fully qualified names in Kotlin code."
    workingDir(rootDir)
    commandLine("python", "scripts/check_fqn.py")
}

val checkFailureResults = tasks.register<Exec>("checkFailureResults") {
    group = "verification"
    description = "Requires Result values for application failures and bounds native exception adapters."
    workingDir(rootDir)
    commandLine("python", "scripts/check_failure_results.py")
}

subprojects {
    tasks.matching { it.name == "check" }.configureEach {
        dependsOn(checkComposition, checkDependencyInjection, checkViewModels, checkScreenBoundaries, checkVisibility, checkFullyQualifiedNames, checkFailureResults)
    }
}

tasks.register("verify") {
    group = "verification"
    description = "Runs repository verification checks."
    dependsOn(checkKoinRegistrations, checkInspections, checkScreenBoundaries, checkComposition, checkDependencyInjection, checkViewModels, checkVisibility, checkFullyQualifiedNames, checkFailureResults)
}

extra["deviceTestAnnotationArgument"] = if (gradle.startParameter.taskNames.any { it == "verifySlow" || it == ":verifySlow" }) {
    "annotation"
} else {
    "notAnnotation"
}

tasks.register("verifySlow") {
    group = "verification"
    description = "Runs tests requiring real delays or deferred Android system events."
    dependsOn(":androidApp:connectedDebugAndroidTest")
}

val appCoverageSources = files(
    "androidApp/src/main/kotlin",
    "androidApp/src/main/java"
)
val appCoverageClassRoots = listOf(
    fileTree("androidApp/build/intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes")
)
val appCoverageClasses = files(appCoverageClassRoots).asFileTree.matching {
    include("com/zoffl/mybot/**")
    exclude("**/R.class", "**/R$*.class", "**/BuildConfig.class")
}
val appCoverageDataRoots = listOf(
    fileTree("androidApp/build/outputs/code_coverage/debugAndroidTest/connected") {
        include("**/*.ec")
    },
    fileTree("androidApp/build/outputs/unit_test_code_coverage/debugUnitTest") {
        include("**/*.exec")
    }
)
val appCoverageData = files(appCoverageDataRoots, fileTree(
    "androidApp/build/outputs/connected_android_test_additional_output/debugAndroidTest/connected"
) {
    include("**/hidden-helper-*.ec")
})
val appCoverageTests = listOf(
    ":androidApp:testDebugUnitTest",
    ":androidApp:connectedDebugAndroidTest"
)
val checkAppCoverageData = tasks.register("checkAppCoverageData") {
    val dataRoots = appCoverageDataRoots
    val classRoots = appCoverageClassRoots
    mustRunAfter(appCoverageTests)
    doLast {
        for (root in dataRoots) {
            check(root.files.any { it.isFile && it.length() > 0 }) {
                "Missing app module coverage data in $root. Run appCoverageReport to collect it."
            }
            check(root.files.all { data -> data.inputStream().use {
                it.read() == 1 && it.read() == 192 && it.read() == 192
            } }) {
                "Invalid Android coverage data in $root. The test process must finish before coverage can be reported."
            }
        }
        for (root in classRoots) {
            check(root.files.any { it.extension == "class" }) {
                "Missing compiled app classes in $root. Run appCoverageReport to compile them."
            }
        }
    }
}
val appCoverageReportFromResults = tasks.register<JacocoReport>("appCoverageReportFromResults") {
    group = "verification"
    description = "Generates app coverage reports from existing test results."
    dependsOn(checkAppCoverageData)
    mustRunAfter(appCoverageTests)
    sourceDirectories.setFrom(appCoverageSources)
    classDirectories.setFrom(appCoverageClasses)
    executionData.setFrom(appCoverageData)
    reports {
        html.required.set(true)
        html.outputLocation.set(layout.buildDirectory.dir("reports/jacoco/app/html"))
        xml.required.set(true)
        xml.outputLocation.set(layout.buildDirectory.file("reports/jacoco/app/app.xml"))
    }
}
val appCoverageReport = tasks.register("appCoverageReport") {
    group = "verification"
    description = "Runs Android app tests and generates combined coverage reports."
    dependsOn(appCoverageTests, appCoverageReportFromResults)
}
tasks.register<JacocoCoverageVerification>("appCoverageVerification") {
    group = "verification"
    description = "Requires 100 percent line and branch coverage across app code."
    dependsOn(appCoverageReport)
    sourceDirectories.setFrom(appCoverageSources)
    classDirectories.setFrom(appCoverageClasses)
    executionData.setFrom(appCoverageData)
    violationRules {
        rule {
            limit {
                counter = "LINE"
                minimum = "1.0".toBigDecimal()
            }
            limit {
                counter = "BRANCH"
                minimum = "1.0".toBigDecimal()
            }
        }
    }
}
