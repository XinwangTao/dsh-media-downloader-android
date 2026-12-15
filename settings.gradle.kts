// Repository order matters on this box: Maven Central (repo.maven.apache.org) is
// reachable but only ~40 KB/s, while the Aliyun mirror does ~8 MB/s. Google's
// dl.google.com is fine (~2.5 MB/s), so it stays first for AndroidX/AGP.
// Mirrors are only a transport detail: artifacts are still the same coordinates.
pluginManagement {
    repositories {
        google()
        maven("https://maven.aliyun.com/repository/public")
        maven("https://maven.aliyun.com/repository/google")
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven("https://maven.aliyun.com/repository/public")
        mavenCentral()
    }
}

rootProject.name = "ShortVideoDownloader"
include(":app")
