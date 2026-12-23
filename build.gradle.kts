plugins {
    id("org.jetbrains.kotlin.jvm") version "2.4.21"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "dev.ewt"
version = "0.2.18"

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

// 优先使用本机已安装的 IntelliJ IDEA 2026.3.1（目录名带 2025.1.3）；
// 可通过 -PideaLocalPath="<IDEA 安装目录>" 覆盖；CI/无本地 IDE 时自动下载 IntelliJ IDEA Community。
val ideaLocalPath: String? = providers.gradleProperty("ideaLocalPath").orNull
    ?: "C:/Program Files/JetBrains/IntelliJ IDEA Community Edition 2025.1.3".takeIf { file(it).isDirectory }

dependencies {
    intellijPlatform {
        if (ideaLocalPath != null) {
            local(ideaLocalPath)
        } else {
            intellijIdeaCommunity("2026.3")
        }
        // Java PSI（PsiClass/PsiMethod/PsiField/PsiVariable 等），用于更精确的代码符号上下文。
        bundledPlugin("com.intellij.java")
    }
    implementation("net.java.dev.jna:jna:5.19.1")
    implementation("net.java.dev.jna:jna-platform:5.19.1")
}

kotlin {
    jvmToolchain(25)
}

intellijPlatform {
    pluginConfiguration {
        name = "Embedded Windows Terminal"
        version = project.version.toString()
        ideaVersion {
            sinceBuild = "263"
            untilBuild = "263.*"
        }
        vendor {
            name = "EWT"
            url = "https://github.com/zhu-hailin/ewt"
            email = "hailin22@foxmail.com"
        }
        description = """
            Embeds a real Windows Terminal window inside an IntelliJ IDEA tool window.
            在 IntelliJ IDEA 右侧工具窗口中嵌入真正的 Windows Terminal。
        """.trimIndent()
    }
    publishing {
        // JetBrains Marketplace 上传令牌：从环境变量 PUBLISH_TOKEN 读取，不写入仓库。
        token = providers.environmentVariable("PUBLISH_TOKEN")
    }
}

tasks {
    runIde {
        // 可选：通过 -PrunIdeProject=<项目目录> 指定启动隔离开发实例时打开的项目。
        (providers.gradleProperty("runIdeProject").orNull)?.takeIf { it.isNotBlank() }?.let { args(it) }
    }
}
