pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven("https://maven-central.storage-download.googleapis.com/maven2")   // Google's copy of Maven Central, which rate-limits some build machines
        mavenCentral()
    }
}
rootProject.name = "ISOPlayer"
include(":app")
