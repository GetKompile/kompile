pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        System.getenv("MAVEN_CENTRAL_MIRROR_URL")
            ?.takeIf { it.isNotBlank() }
            ?.let { mirrorUrl -> maven { url = uri(mirrorUrl) } }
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
        System.getenv("MAVEN_CENTRAL_MIRROR_URL")
            ?.takeIf { it.isNotBlank() }
            ?.let { mirrorUrl -> maven { url = uri(mirrorUrl) } }
        mavenCentral()
    }
}

rootProject.name = "KompileChatLocal"
include(":app")
