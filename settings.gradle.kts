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

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "universal-android-downloader"

include(":app")

include(":core:common")
include(":core:model")
include(":core:network")
include(":core:security")
include(":core:storage")
include(":core:database")
include(":core:download")
include(":core:ui")
include(":core:testing")

include(":providers:direct")
include(":providers:bunkr")
include(":providers:cyberdrop")
include(":providers:mega")
include(":providers:gofile")
include(":providers:erome")

include(":feature:home")
include(":feature:queue")
include(":feature:albums")
include(":feature:library")
include(":feature:history")
include(":feature:settings")
include(":feature:provider")
