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
        // Tesseract4Android (Bangla + English OCR engine) is published on JitPack
        maven { url = uri("https://jitpack.io") }
    }
}

rootProject.name = "PaperLens"
include(":app")
