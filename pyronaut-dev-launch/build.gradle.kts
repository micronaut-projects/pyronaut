plugins {
    id("io.micronaut.build.internal.pyronaut-module")
}

// What the launcher of any guest language shares when it runs a project in the development runtime of micronaut-dev:
// the manifest the runtime reads, the marker of a process that asks to be started again, a launcher that writes it,
// and the listener that reports the test runs to an editor. Nothing here is of Python or needs it on the class path.
// The manifest and the marker need no micronaut-dev either, so a command that only writes them does not carry it.
val coreVersion = providers.gradleProperty("pyronaut.micronaut.core.version").get()

dependencies {
    compileOnly("io.micronaut:micronaut-dev:$coreVersion")
    implementation(mnLogging.slf4j.api)
    implementation(mnTest.junit.platform.launcher)

    testImplementation("io.micronaut:micronaut-dev:$coreVersion")
    testImplementation(mnTest.junit.jupiter.api)
    testImplementation(mnTest.junit.jupiter.engine)
}
