plugins {
    java
    id("me.qoomon.git-versioning") version "7.0.0"
    id("org.springframework.boot") version "4.2.0"
    id("io.spring.dependency-management") version "1.1.7"
}

group = "top.bcw2"
// 版本从 git 标签派生：v* 标签上取标签版本；其余分支/提交取最近标签的下一 patch + -SNAPSHOT
// （无任何标签按 0.0.0 起算 → 0.0.1-SNAPSHOT）。非 git 目录回落下面的默认值；
// 显式传入 -Pversion=<version> 时跳过派生、直接用传入值。
val explicitVersion = providers.gradleProperty("version")
version = explicitVersion.getOrElse("0.0.1-SNAPSHOT")
if (!explicitVersion.isPresent) {
    gitVersioning.apply {
        describeTagPattern = "v.*"
        refs {
            tag("v(?<version>.*)") {
                version = "\${ref.version}"
            }
            branch(".+") {
                // HEAD 正落在 v* 标签上时也取标签版本（分支匹配优先于标签，需显式打开）
                considerTagsOnBranches = true
                version = "\${describe.tag.version.major}.\${describe.tag.version.minor}.\${describe.tag.version.patch.next}-SNAPSHOT"
            }
        }
        rev {
            version = "\${describe.tag.version.major}.\${describe.tag.version.minor}.\${describe.tag.version.patch.next}-SNAPSHOT"
        }
    }
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
    // GitHub Actions 上直连官方源
    if (providers.environmentVariable("GITHUB_ACTIONS").orNull == null) {
        maven("https://maven.aliyun.com/repository/public")
    }
    mavenCentral()
}

dependencies {
    implementation(libs.spring.boot.starter.webmvc)
    implementation(libs.spring.boot.starter.actuator)
    implementation(libs.micrometer.registry.prometheus)
    implementation(libs.aspectjweaver)
    implementation(libs.spring.boot.starter.data.redis)
    implementation(libs.spring.boot.starter.security.oauth2.authorization.server)
    implementation(libs.spring.boot.starter.flyway)
    implementation(libs.flyway.mysql)
    implementation(libs.bucket4j.core)
    implementation(libs.zstd.jni)
    runtimeOnly(libs.mysql.connector.j)

    testImplementation(libs.spring.boot.starter.test)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test> {
    useJUnitPlatform()
    // zstd-jni 通过 JNI 加载本地库（issue #17）。
    jvmArgs("--enable-native-access=ALL-UNNAMED")
    // Mockito 的 inline mock maker 要在同进程内挂 ByteBuddy agent；JDK 21+ 默认要求
    // 显式允许动态加载 agent 与 self-attach，否则测试会在初始化阶段就报
    // 「Could not initialize inline Byte Buddy mock maker」。
    jvmArgs("-XX:+EnableDynamicAgentLoading", "-Djdk.attach.allowAttachSelf=true")
}

tasks.named<org.springframework.boot.gradle.tasks.run.BootRun>("bootRun") {
    jvmArgs("--enable-native-access=ALL-UNNAMED")
}

/// 仓库根目录（Gradle 根工程就是 backend/）。
val repoRoot = rootDir.parentFile

/// 前端单页应用产物目录（`pnpm --filter slotsync-webui build` 的输出）。
val frontendDist = repoRoot.resolve("frontend/dist")

/// 前端产物在 jar 里的落点：classpath:/static/（Spring Boot 默认静态资源位置）。
val frontendStatic = layout.buildDirectory.dir("generated/frontend-static")

/// PATH 上是否有 pnpm（Windows 的可执行文件是 pnpm.cmd，Unix 是 pnpm）。
fun pnpmOnPath(): Boolean {
    val path = System.getenv("PATH") ?: return false
    val names = listOf("pnpm", "pnpm.cmd", "pnpm.exe", "pnpm.bat")
    return path.split(File.pathSeparatorChar).any { dir ->
        names.any { name -> File(dir, name).isFile }
    }
}

/// 能不能就地构建前端：pnpm 在 PATH 上，且工作区依赖已经装过（repoRoot/node_modules）。
///
/// CI 里前端由独立的 frontend job 构建，产物放回 frontend/dist 再交给后端打包，
/// 后端 job 不装 Node 依赖，因此这里必须跳过，不能让后端构建依赖前端工具链。
fun frontendBuildable(): Boolean = pnpmOnPath() && repoRoot.resolve("node_modules").isDirectory

/// 可选任务：构建前端（需要 Node ≥ 22 与 pnpm）。
///
/// PATH 上没有 pnpm 时跳过：CI 里前端由独立的 frontend job 构建并把产物放回 frontend/dist，
/// 本地没有 pnpm 时后端也能独立构建（WebUI 走服务端兜底页）。
val buildFrontend = tasks.register<Exec>("buildFrontend") {
    group = "build"
    description = "构建前端单页应用（需要 pnpm）"
    workingDir = repoRoot
    commandLine("pnpm", "--filter", "slotsync-webui", "build")
    onlyIf { frontendBuildable() }
}

/// 把前端产物拷进 jar；产物不存在时跳过（后端可以独立构建与部署，WebUI 走服务端兜底页）。
val copyFrontendDist = tasks.register<Copy>("copyFrontendDist") {
    group = "build"
    description = "把 frontend/dist 复制到 jar 的 static/ 下"
    dependsOn(buildFrontend)
    from(frontendDist) {
        include("index.html")
        include("assets/**")
    }
    into(frontendStatic)
    onlyIf { frontendDist.isDirectory }
}

tasks.named<ProcessResources>("processResources") {
    dependsOn(copyFrontendDist)
    from(frontendStatic) {
        into("static")
    }
}

/// 配置模板生成工具：读取 `@ConfigurationProperties` 类的代码默认值，重写 `application.yml.template` 中 `# >>> generated` 之后的应用配置部分
val configTools: SourceSet by sourceSets.creating {
    java.setSrcDirs(listOf("src/configTools/java"))
    compileClasspath += sourceSets.main.get().output + sourceSets.main.get().runtimeClasspath
    runtimeClasspath += output + compileClasspath
}

val configTemplateFile = layout.projectDirectory.file("src/main/resources/application.yml.template")

tasks.register<JavaExec>("generateConfigTemplate") {
    group = "build"
    description = "从代码内联默认值生成配置模版的应用部分"
    dependsOn(tasks.named("compileConfigToolsJava"))
    classpath = configTools.runtimeClasspath + sourceSets.main.get().runtimeClasspath
    mainClass.set("top.bcw2.slotsync.tools.ConfigTemplateGenerator")
    args(configTemplateFile.asFile.absolutePath)
}

tasks.register<JavaExec>("checkConfigTemplate") {
    group = "verification"
    description = "校验配置模版的应用部分与代码默认值生成结果一致"
    dependsOn(tasks.named("compileConfigToolsJava"))
    classpath = configTools.runtimeClasspath + sourceSets.main.get().runtimeClasspath
    mainClass.set("top.bcw2.slotsync.tools.ConfigTemplateGenerator")
    args(configTemplateFile.asFile.absolutePath, "--check")
}
