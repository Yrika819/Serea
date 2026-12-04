pluginManagement {
    repositories {
        google()
        // Prefer Maven Central's primary alternate endpoint when the canonical host is rate-limited.
        maven { url = uri("https://repo1.maven.org/maven2/") }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven { url = uri("https://repo1.maven.org/maven2/") }
        mavenCentral()
    }
}
rootProject.name = "SereaAndroid"
include(":app", ":r25-ime-test")
