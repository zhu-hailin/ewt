plugins {
    id("org.jetbrains.kotlin.jvm") version "2.4.21"
    id("org.jetbrains.intellij.platform") version "2.20.1"
}

group = "dev.ewt"
version = "0.1.0"

repositories {
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        // 默认使用本机已安装的 IntelliJ IDEA 2026.3.1（目录名带 2025.1.3）；
        // 可通过 -PideaLocalPath="<IDEA 安装目录>" 覆盖。
        local(
            providers.gradleProperty("ideaLocalPath")
                .orElse("C:/Program Files/JetBrains/IntelliJ IDEA Community Edition 2025.1.3")
                .get()
        )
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
        }
        description = """
            Embeds a real Windows Terminal window inside an IntelliJ IDEA tool window.
            在 IntelliJ IDEA 右侧工具窗口中嵌入真正的 Windows Terminal。
        """.trimIndent()
    }
}

tasks {
    runIde {
        // 可选：通过 -PrunIdeProject=<项目目录> 指定启动隔离开发实例时打开的项目。
        (providers.gradleProperty("runIdeProject").orNull)?.takeIf { it.isNotBlank() }?.let { args(it) }
    }
}
