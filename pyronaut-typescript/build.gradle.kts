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
    // what a native executable is built with beside its class path: the metadata of the libraries, as Pyronaut selects it
    implementation(project(":micronaut-pyronaut-native-metadata"))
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

// What the command was built with, as a class: a project it creates is one for the Micronaut Core it compiles and
// runs the project with. A class and no resource, so that a native executable has it without being told.
val commandVersions = tasks.register("commandVersions") {
    group = "build"
    description = "Writes the versions of Micronaut the command is built with as a class."
    val core = providers.gradleProperty("pyronaut.micronaut.core.version")
    val platform = providers.gradleProperty("pyronaut.micronaut.platform.version")
    val metadata = libs.versions.graalvm.reachability.metadata
    val command = project.version.toString()
    val typescript = providers.gradleProperty("pyronaut.typescript.compiler.version")
    // the compiler a checkout of Core that is built from source pins, which it accepts alone
    val corePackage = (gradle.extra.properties["pyronaut.micronaut.core.checkout"] as File?)
        ?.resolve(".github/typescript/package.json")?.takeIf { it.isFile }
    val generated = layout.buildDirectory.dir("generated/sources/commandVersions")
    inputs.property("core", core)
    inputs.property("platform", platform)
    inputs.property("metadata", metadata)
    inputs.property("command", command)
    inputs.property("typescript", typescript)
    if (corePackage != null) {
        inputs.file(corePackage).withPropertyName("corePackage").withPathSensitivity(PathSensitivity.NONE)
    }
    outputs.dir(generated)
    doLast {
        if (corePackage != null) {
            @Suppress("UNCHECKED_CAST")
            val pinned = ((groovy.json.JsonSlurper().parse(corePackage) as Map<String, Any?>)["optionalDependencies"] as Map<String, Any?>?)
                ?.filterKeys { it.startsWith("@typescript/typescript-") }?.values?.toSet().orEmpty()
            if (pinned != setOf(typescript.get())) {
                throw GradleException("pyronaut.typescript.compiler.version is ${typescript.get()}, and the Micronaut Core at " +
                    "${corePackage.parentFile.parentFile.parentFile} works with the TypeScript compiler $pinned: set it to the release Core pins")
            }
        }
        val file = generated.get().file("io/micronaut/pyronaut/typescript/CommandVersions.java").asFile
        file.parentFile.mkdirs()
        file.writeText(
            "package io.micronaut.pyronaut.typescript;\n\n" +
                "/** The version of this command, the versions of Micronaut it was built with, and the TypeScript compiler that Micronaut works with. Written by the build. */\n" +
                "final class CommandVersions {\n" +
                "    static final String COMMAND = \"${command}\";\n" +
                "    static final String CORE = \"${core.get()}\";\n" +
                "    static final String PLATFORM = \"${platform.get()}\";\n" +
                "    static final String REACHABILITY_METADATA = \"${metadata.get()}\";\n" +
                "    static final String TYPESCRIPT = \"${typescript.get()}\";\n\n" +
                "    private CommandVersions() {\n    }\n}\n"
        )
    }
}
sourceSets.main {
    java.srcDir(commandVersions)
}

tasks {
    startScripts {
        applicationName = "micronaut"
    }
}
