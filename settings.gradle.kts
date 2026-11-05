pluginManagement {
    repositories {
        // 本机离线依赖缓存（不存在时自动跳过，clone 到别的机器也能直接构建）
        val localM2 = file("D:/data/local-m2")
        if (localM2.isDirectory) maven { url = uri(localM2) }
        maven { url = uri("https://maven.aliyun.com/repository/central") }
        maven { url = uri("https://repo.huaweicloud.com/repository/maven/") }
        maven { url = uri("https://maven.aliyun.com/repository/gradle-plugin") }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        val localM2 = file("D:/data/local-m2")
        if (localM2.isDirectory) maven { url = uri(localM2) }
        maven { url = uri("https://maven.aliyun.com/repository/central") }
        maven { url = uri("https://repo.huaweicloud.com/repository/maven/") }
        google()
        mavenCentral()
    }
}
rootProject.name = "NetSpeedMonitor"
include(":app")
