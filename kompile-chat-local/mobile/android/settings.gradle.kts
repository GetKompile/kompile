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
        System.getenv("KOMPILE_MAVEN_REPO")
            ?.takeIf { it.isNotBlank() }
            ?.let { repositoryPath -> maven { url = uri(repositoryPath) } }
        mavenLocal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        System.getenv("KOMPILE_MAVEN_REPO")
            ?.takeIf { it.isNotBlank() }
            ?.let { repositoryPath -> maven { url = uri(repositoryPath) } }
        mavenLocal()
        System.getenv("DL4J_MAVEN_REPOSITORY_URL")
            ?.takeIf { it.isNotBlank() }
            ?.let { snapshotUrl -> maven { url = uri(snapshotUrl) } }
        google()
        mavenCentral()
    }
}

rootProject.name = "KompileChatLocal"
include(":app")
