pluginManagement {
    repositories {
        // 本地/内网走阿里云镜像；GitHub Actions 上直连官方源。
        if (providers.environmentVariable("GITHUB_ACTIONS").orNull == null) {
            maven("https://maven.aliyun.com/repository/gradle-plugin")
        }
        gradlePluginPortal()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "slotsync"