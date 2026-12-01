// Google Maven is blocked from Iran, so Google groups come from the Myket mirror.
val googleGroups = """(com\.android|androidx|com\.google\.android|com\.google\.testing\.platform)(\..*)?"""

pluginManagement {
    val g = """(com\.android|androidx|com\.google\.android|com\.google\.testing\.platform)(\..*)?"""
    repositories {
        maven("https://maven.myket.ir") { content { includeGroupByRegex(g) } }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositories {
        maven("https://maven.myket.ir") { content { includeGroupByRegex(googleGroups) } }
        mavenCentral()
    }
}
rootProject.name = "FRegister"
include(":app")
