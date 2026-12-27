plugins {
    alias(libs.plugins.androidAssetPack)
}

assetPack {
    packName.set("runtimeAssets")
    dynamicDelivery {
        deliveryType.set("install-time")
    }
}

val generatedEnvironmentAssets = rootProject.layout.projectDirectory.dir("androidApp/build/generated/environment/assets")

val syncRuntimeAssets = tasks.register<Sync>("syncRuntimeAssets") {
    dependsOn(":androidApp:prepareEnvironment")
    from(generatedEnvironmentAssets) {
        include("runtime/environment/**")
    }
    into(layout.projectDirectory.dir("src/main/assets"))
}

tasks.configureEach {
    if (name != "syncRuntimeAssets") {
        dependsOn(syncRuntimeAssets)
    }
}
