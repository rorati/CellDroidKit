pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("androidx.*")
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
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

rootProject.name = "CellDroidKit"
include(":module-api", ":core-runtime", ":core-pkg", ":save-kit", ":native-crypto", ":pkg-kit", ":iso-kit", ":plugin-kit", ":cdk-smoke-module", ":cdk-save-module", ":app")
include(":cdk-trophy-tools", ":cdk-downloads-updates", ":cdk-files-pkg-server", ":cdk-backup-center", ":cdk-theme-editor")
