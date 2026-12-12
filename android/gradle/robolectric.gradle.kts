// Robolectric for the JVM screen tests of the Android apps (docs/TESTING.md › "Screen tests"), applied by
// app/build.gradle.kts and client/build.gradle.kts. Robolectric would download its Android framework jar
// (android-all-instrumented, ~210 MB) from Maven Central on the first test run, outside Gradle and its mirrors. Here
// Gradle resolves that jar like any other dependency (through the repositories and mirrors in settings.gradle.kts, cached
// by CI's setup-gradle), and the tests read it from a robolectric-deps.properties file, so a test run never downloads.
//
// One Android version for every screen test: SDK 35, Android 15 (Robolectric runs 36 only on Java 21; the build uses
// 17), set in each app's src/test/resources/robolectric.properties. The jar's version must be the one this
// Robolectric release asks for (org.robolectric.plugins.DefaultSdkProvider); change both together.

val robolectricVersion = "4.18"
val androidAll = "org.robolectric:android-all-instrumented:15-robolectric-14663667-2-i7"

val robolectricSdk: Configuration by configurations.creating {
    isCanBeConsumed = false
    isTransitive = false
}

dependencies {
    "testImplementation"("org.robolectric:robolectric:$robolectricVersion")
    robolectricSdk(androidAll)
}

val robolectricDeps = layout.buildDirectory.file("robolectric/robolectric-deps.properties")
val writeRobolectricDeps by tasks.registering {
    val jars: FileCollection = robolectricSdk
    inputs.files(jars)
    outputs.file(robolectricDeps)
    doLast {
        val f = robolectricDeps.get().asFile
        f.parentFile.mkdirs()
        // Properties syntax: escape the colons in the key and the backslashes of a Windows path.
        val key = androidAll.replace(":", "\\:")
        f.writeText("$key=${jars.singleFile.absolutePath.replace("\\", "\\\\")}\n")
    }
}

tasks.withType<Test>().configureEach {
    dependsOn(writeRobolectricDeps)
    inputs.files(robolectricSdk).withPropertyName("robolectricSdk")
    systemProperty("robolectric-deps.properties", robolectricDeps.get().asFile.absolutePath)
    systemProperty("robolectric.logging.enabled", "false")
    // Screen tests start an Android framework per test class: a few test JVMs in parallel keep the run short.
    maxParallelForks = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
    maxHeapSize = "2g"
}
