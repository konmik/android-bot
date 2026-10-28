import org.gradle.testing.jacoco.tasks.JacocoCoverageVerification
import org.gradle.testing.jacoco.tasks.JacocoReport

plugins {
    jacoco
    // this is necessary to avoid the plugins to be loaded multiple times
    // in each subproject's classloader
    alias(libs.plugins.androidApplication) apply false
    alias(libs.plugins.androidLibrary) apply false
    alias(libs.plugins.androidMultiplatformLibrary) apply false
    alias(libs.plugins.composeMultiplatform) apply false
    alias(libs.plugins.composeCompiler) apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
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

tasks.register("verify") {
    group = "verification"
    description = "Runs repository verification checks."
    dependsOn(checkKoinRegistrations, checkInspections)
}

extra["deviceTestAnnotationArgument"] = if (gradle.startParameter.taskNames.any { it == "verifySlow" || it == ":verifySlow" }) {
    "annotation"
} else {
    "notAnnotation"
}

tasks.register("verifySlow") {
    group = "verification"
    description = "Runs tests requiring real delays or deferred Android system events."
    dependsOn(":androidApp:connectedDebugAndroidTest", ":shared:connectedAndroidDeviceTest")
}

val appCoverageSources = files(
    "androidApp/src/main/kotlin",
    "androidApp/src/main/java",
    "shared/src/commonMain/kotlin",
    "shared/src/androidMain/kotlin"
)
val appCoverageClassRoots = listOf(
    fileTree("androidApp/build/intermediates/built_in_kotlinc/debug/compileDebugKotlin/classes"),
    fileTree("androidApp/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes"),
    fileTree("shared/build/classes/kotlin/android/main")
)
val appCoverageClasses = files(appCoverageClassRoots).asFileTree.matching {
    include("com/zoffl/mybot/**")
    exclude("**/R.class", "**/R$*.class", "**/BuildConfig.class")
}
val appCoverageDataRoots = listOf(
    fileTree("androidApp/build/outputs/code_coverage/debugAndroidTest/connected") {
        include("**/*.ec")
    },
    fileTree("shared/build/outputs/code_coverage/androidDeviceTest/connected") {
        include("**/*.ec")
    }
)
val appCoverageData = files(appCoverageDataRoots, fileTree("shared/build/outputs/unit_test_code_coverage/androidHostTest") {
    include("**/*.exec")
}, fileTree(
    "androidApp/build/outputs/connected_android_test_additional_output/debugAndroidTest/connected"
) {
    include("**/hidden-helper-*.ec")
})
val appCoverageTests = listOf(
    ":shared:testAndroidHostTest",
    ":androidApp:connectedDebugAndroidTest",
    ":shared:connectedAndroidDeviceTest"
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
