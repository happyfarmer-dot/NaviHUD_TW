pluginManagement {
    repositories {
        google()
        maven { setUrl("https://maven-central.storage-download.googleapis.com/maven2/") }
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven { setUrl("https://maven-central.storage-download.googleapis.com/maven2/") }
    }
}

rootProject.name = "NaviHUD_TW"
include(":app")
