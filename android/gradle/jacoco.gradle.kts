// JaCoCo unit-test coverage reports for :core, :app, :helper and :client (tools/check-coverage.py).
// Applied by android/build.gradle.kts to those four modules; works with -Ptether.libraryOnly=true as well.
apply(plugin = "jacoco")

extensions.configure<JacocoPluginExtension> {
    toolVersion = "0.8.12"
}

tasks.withType<Test>().configureEach {
    extensions.configure<JacocoTaskExtension> {
        isIncludeNoLocationClasses = true
        excludes = listOf("jdk.internal.*")
    }
}

val jacocoExcludes = listOf(
    "**/R.class",
    "**/R$*.class",
    "**/BuildConfig.*",
    "**/Manifest*.*",
    "**/*Test*.*"
)

val jacocoDebugReport = tasks.register<JacocoReport>("jacocoDebugReport") {
    reports {
        xml.required.set(true)
        xml.outputLocation.set(layout.buildDirectory.file("reports/jacoco/jacocoDebugReport.xml"))
        html.required.set(false)
    }
    sourceDirectories.setFrom(files("src/main/java", "src/main/kotlin"))
}

pluginManager.withPlugin("org.jetbrains.kotlin.jvm") {
    jacocoDebugReport.configure {
        dependsOn("test")
        executionData.setFrom(fileTree(layout.buildDirectory.dir("jacoco")) { include("*.exec") })
        classDirectories.setFrom(
            files(
                fileTree(layout.buildDirectory.dir("classes/kotlin/main")) { exclude(jacocoExcludes) },
                fileTree(layout.buildDirectory.dir("classes/java/main")) { exclude(jacocoExcludes) }
            )
        )
    }
}

pluginManager.withPlugin("com.android.base") {
    jacocoDebugReport.configure {
        dependsOn("testDebugUnitTest")
        executionData.setFrom(
            fileTree(layout.buildDirectory.dir("outputs/unit_test_code_coverage/debugUnitTest")) {
                include("*.exec")
            }
        )
        classDirectories.setFrom(
            files(
                fileTree(layout.buildDirectory.dir("tmp/kotlin-classes/debug")) { exclude(jacocoExcludes) },
                fileTree(layout.buildDirectory.dir("intermediates/javac/debug/compileDebugJavaWithJavac/classes")) { exclude(jacocoExcludes) }
            )
        )
    }
}
