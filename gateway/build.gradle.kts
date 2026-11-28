val application = project(":rewrite")

extra["sourceCheckModule"] = rootProject.relativePath(application.projectDir)
apply(from = rootProject.file("android-tooling/gradle/source-checks.gradle"))

val sourceCheckTasks = extra["sourceCheckTasks"] as List<*>

tasks.register("checkAll") {
    group = "verification"
    description = "Runs the gateway app's source checks, inspections, lint, and tests."
    dependsOn(sourceCheckTasks)
    dependsOn(
        "${application.path}:check",
        "${application.path}:lintRelease",
        "${application.path}:connectedDebugAndroidTest",
    )
}
