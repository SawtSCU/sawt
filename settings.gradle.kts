// Auto-detect Android SDK location if not explicitly provided via local.properties or env vars
val localPropsFile = file("local.properties")
if (!localPropsFile.exists() && System.getenv("ANDROID_HOME").isNullOrEmpty() && System.getenv("ANDROID_SDK_ROOT").isNullOrEmpty()) {
    val os = System.getProperty("os.name").lowercase()
    val userHome = System.getProperty("user.home")
    val defaultSdkPath = when {
        os.contains("win") -> System.getenv("LOCALAPPDATA")?.let { "$it/Android/Sdk" }
        os.contains("mac") -> "$userHome/Library/Android/sdk"
        else -> "$userHome/Android/Sdk"
    }
    if (defaultSdkPath != null && file(defaultSdkPath).isDirectory) {
        localPropsFile.writeText("sdk.dir=${defaultSdkPath.replace('\\', '/')}\n")
    }
}

pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
    }
}

rootProject.name = "sawt"
if (file("apps/api").isDirectory) {
    include(":apps:api")
}
if (file("apps/gateway").isDirectory) {
    include(":apps:gateway")
}
if (file("apps/android").isDirectory) {
    include(":apps:android")
}
