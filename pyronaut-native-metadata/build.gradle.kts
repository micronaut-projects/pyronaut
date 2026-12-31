plugins {
    id("io.micronaut.build.internal.pyronaut-module")
}

// What a native executable of an application of any guest language is built with beside its class path: the
// metadata the GraalVM reachability metadata repository has for the libraries of the application, and the options
// of native-image that follow from it. The native build of Pyronaut's Python projects and the command of the
// TypeScript projects select the same directories and leave out the same bundled configurations.
dependencies {
    implementation(libs.graalvm.reachability.metadata)

    testImplementation(mnTest.junit.jupiter.api)
    testImplementation(mnTest.junit.jupiter.engine)
}
