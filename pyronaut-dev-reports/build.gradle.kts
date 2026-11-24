plugins {
    id("io.micronaut.build.internal.pyronaut-module")
}

// What the development runtime reports of its test runs to an editor, whatever language the tests are written in:
// a listener of micronaut-dev, with nothing of Python on its class path. The launcher of a language puts this jar
// beside the development runtime, which finds the listener as a service.
val coreVersion = providers.gradleProperty("pyronaut.micronaut.core.version").get()

dependencies {
    compileOnly("io.micronaut:micronaut-dev:$coreVersion")
    implementation(mnLogging.slf4j.api)

    testImplementation("io.micronaut:micronaut-dev:$coreVersion")
    testImplementation(mnTest.junit.jupiter.api)
    testImplementation(mnTest.junit.jupiter.engine)
}
