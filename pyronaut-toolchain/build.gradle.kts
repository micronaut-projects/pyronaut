plugins {
    id("io.micronaut.build.internal.pyronaut-module")
}

// Finds the JDK a command of any guest language runs its tools and the application with, and downloads one where
// the machine has none: what Pyronaut's Python front end does for itself, in Java, so that a command that is a
// native executable can do it before any JVM exists. It keeps the JDKs where Pyronaut keeps them.
dependencies {
    implementation(project(":micronaut-pyronaut-config-model"))

    testImplementation(mnTest.junit.jupiter.api)
    testImplementation(mnTest.junit.jupiter.engine)
}
