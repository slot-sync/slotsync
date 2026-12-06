plugins {
    java
    id("org.springframework.boot") version "4.2.0"
    id("io.spring.dependency-management") version "1.1.7"
}

group = "top.bcw2"
version = "0.0.1-SNAPSHOT"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
    // 本地/内网走阿里云镜像；GitHub Actions 上直连官方源。
    if (providers.environmentVariable("GITHUB_ACTIONS").orNull == null) {
        maven("https://maven.aliyun.com/repository/public")
    }
    mavenCentral()
}

dependencies {
    implementation(libs.spring.boot.starter.webmvc)
    implementation(libs.spring.boot.starter.actuator)
    implementation(libs.spring.boot.starter.security.oauth2.authorization.server)
    implementation(libs.spring.boot.starter.flyway)
    implementation(libs.flyway.mysql)
    runtimeOnly(libs.mysql.connector.j)
}