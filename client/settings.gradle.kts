pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // WebRTC maven
        maven { url = uri("https://jitpack.io") }
        // libuvccamera (UVC USB camera for Android TV)
        maven { url = uri("https://jitpack.io") }
    }
}

rootProject.name = "homebell-client"

include(":core")
include(":mobile")
include(":tv")
