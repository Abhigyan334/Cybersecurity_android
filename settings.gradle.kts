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
        // Kadb 2.1.4 depends on com.github.Flyfish233:spake2-java:1.1.1, published on JitPack.
        maven("https://jitpack.io")
    }
}

rootProject.name = "ldah-harness"

include(":app")
// Add include(":controller") when the operator app module starts (D39).
