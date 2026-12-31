plugins {
    id("io.micronaut.build.internal.pyronaut-module")
    id("application")
}

// The command of a TypeScript project: a front end over what Pyronaut resolves, locks and packages with. It compiles
// and runs nothing itself; the compile tool and the launcher of development mode are modules of Micronaut Core that
// it resolves as dependencies of the project and starts in a JVM of their own.
dependencies {
    implementation(project(":micronaut-pyronaut-config-model"))
    // the resolver and the lock of Pyronaut, without its installer and so without Python
    implementation(project(":micronaut-pyronaut-resolve"))
    implementation(project(":micronaut-pyronaut-jar-build"))
    // finds the JDK the tools and the application run with, or downloads one
    implementation(project(":micronaut-pyronaut-toolchain"))
    // the tree the reader of the project model takes
    implementation(mn.micronaut.json.core)
    // what writes the manifest of development mode and reads the marker of a relaunch, and beside the launcher
    // in a JVM of its own, the launcher itself and what reports the test runs to an editor
    implementation(project(":micronaut-pyronaut-dev-launch"))
    // starts and stops the server of test resources, as the build plugins of Micronaut do
    implementation(libs.micronaut.test.resources.build.tools)

    testImplementation(mnTest.junit.jupiter.api)
    testImplementation(mnTest.junit.jupiter.engine)
}

application {
    mainClass = "io.micronaut.pyronaut.typescript.MicronautMain"
}

tasks {
    startScripts {
        applicationName = "micronaut"
    }
}
