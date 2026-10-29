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

apply(from = rootProject.file("android-app-strategy/gradle/quality.gradle"))
