plugins {
    id("io.micronaut.build.internal.pyronaut-module")
    id("application")
}

// The command of a TypeScript project: a front end over what Pyronaut resolves, locks and packages with. It compiles
// and runs nothing itself; the compile tool and the launcher of development mode are modules of Micronaut Core that
// it resolves as dependencies of the project and starts in a JVM of their own.
dependencies {
    implementation(project(":micronaut-pyronaut-config-model"))
    implementation(project(":micronaut-pyronaut-install"))
    implementation(project(":micronaut-pyronaut-jar-build"))
    // finds the JDK the tools and the application run with, or downloads one
    implementation(project(":micronaut-pyronaut-toolchain"))
    // the tree the reader of the project model takes
    implementation(mn.micronaut.json.core)
    // what writes the manifest of development mode and reads the marker of a relaunch, and beside the launcher
    // in a JVM of its own, the launcher itself and what reports the test runs to an editor
    implementation(project(":micronaut-pyronaut-dev-launch"))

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

// The installer of Pyronaut depends on what compiles and runs Python, GraalPy with it, for the sources it reads
// directly. The command of a TypeScript project resolves and packages, and runs none of that: left out, the
// distribution is a tenth of the size.
configurations.runtimeClasspath {
    exclude(group = "org.graalvm.python")
    exclude(group = "org.graalvm.polyglot")
    exclude(group = "org.graalvm.truffle")
    exclude(group = "org.graalvm.regex")
    exclude(group = "org.graalvm.shadowed")
    exclude(group = "org.graalvm.tools")
    exclude(group = "org.graalvm.sdk")
    exclude(group = "io.micronaut", module = "micronaut-inject-python")
    exclude(group = "io.micronaut", module = "micronaut-context-python")
}
