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

apply(from = rootProject.file("android-tooling/gradle/quality.gradle"))

val checkRuntimeTests = tasks.register<Exec>("checkRuntimeTests") {
    group = "verification"
    description = "Runs the runtime tests."
    workingDir(rootDir)
    commandLine(listOf("node", "--test") + fileTree("tests/runtime") {
        include("*.test.mjs")
    }.files.sortedBy { it.name }.map { it.absolutePath })
}

tasks.named("check") {
    dependsOn(checkRuntimeTests, ":rewrite:checkSourceNames", ":rewrite:checkDataClasses", ":rewrite:checkComponentArchitecture")
}

tasks.named("verify") {
    dependsOn(":rewrite:checkSourceNames", ":rewrite:checkDataClasses", ":rewrite:checkComponentArchitecture")
}
