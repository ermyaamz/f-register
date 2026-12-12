plugins {
    id("com.android.application") version "8.13.2" apply false
    id("com.android.library") version "8.13.2" apply false
    id("org.jetbrains.kotlin.android") version "2.2.21" apply false
    id("org.jetbrains.kotlin.jvm") version "2.2.21" apply false
    id("org.jetbrains.dokka") version "2.3.0" apply false
}

subprojects {
    if (name in listOf("core", "app", "helper", "client")) {
        apply(from = rootProject.file("gradle/jacoco.gradle.kts"))
    }
}

// F register: build with the build-tools already installed (Google's SDK download is blocked from Iran).
subprojects {
    listOf("com.android.application", "com.android.library").forEach { id ->
        pluginManager.withPlugin(id) {
            extensions.configure<com.android.build.gradle.BaseExtension>("android") { buildToolsVersion = "36.0.0" }
        }
    }
}
