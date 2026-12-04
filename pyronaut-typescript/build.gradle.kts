import org.apache.tools.ant.filters.ReplaceTokens

plugins {
    id("io.micronaut.build.internal.pyronaut-module")
    id("application")
    id("org.graalvm.buildtools.native")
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
    val core = providers.gradleProperty("pyronaut.micronaut.core.version")
    val platform = providers.gradleProperty("pyronaut.micronaut.platform.version")
    val metadata = libs.versions.graalvm.reachability.metadata
    val command = project.version.toString()
    val generated = layout.buildDirectory.dir("generated/sources/commandVersions")
    inputs.property("core", core)
    inputs.property("platform", platform)
    inputs.property("metadata", metadata)
    inputs.property("command", command)
    outputs.dir(generated)
    doLast {
        val file = generated.get().file("io/micronaut/pyronaut/typescript/CommandVersions.java").asFile
        file.parentFile.mkdirs()
        file.writeText(
            "package io.micronaut.pyronaut.typescript;\n\n" +
                "/** The version of this command, and the versions of Micronaut it was built with. Written by the build. */\n" +
                "final class CommandVersions {\n" +
                "    static final String COMMAND = \"${command}\";\n" +
                "    static final String CORE = \"${core.get()}\";\n" +
                "    static final String PLATFORM = \"${platform.get()}\";\n" +
                "    static final String REACHABILITY_METADATA = \"${metadata.get()}\";\n\n" +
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

// The command as a native executable: what an npm package carries for each platform
graalvmNative {
    binaries {
        named("main") {
            imageName.set("micronaut")
            sharedLibrary.set(false)
            mainClass.set("io.micronaut.pyronaut.typescript.MicronautMain")
            buildArgs.addAll("--no-fallback", "-Os", "--enable-url-protocols=https")
        }
    }
}

// The npm packages of the command: @micronaut-projects/cli, which starts the command of the platform it is installed on,
// @micronaut-projects/cli-<platform>, which has that command and the jars it starts beside it, and create-micronaut, what
// `npm create micronaut` runs. -Pnpm.version names their version, the version of Pyronaut by default, and
// -Pnpm.platform the platform of the package of the command, the one of the machine by default.
val npmPlatforms = mapOf(
    "darwin-arm64" to "macOS on arm64",
    "linux-arm64" to "Linux on arm64",
    "linux-x64" to "Linux on x64",
    "win32-x64" to "Windows on x64",
)
val npmVersion = providers.gradleProperty("npm.version").orElse(provider { project.version.toString() })
val npmPlatform = providers.gradleProperty("npm.platform").orElse(provider {
    val os = System.getProperty("os.name").lowercase()
    val system = when {
        os.contains("mac") -> "darwin"
        os.contains("windows") -> "win32"
        else -> "linux"
    }
    val arch = when (System.getProperty("os.arch").lowercase()) {
        "aarch64", "arm64" -> "arm64"
        "x86_64", "amd64" -> "x64"
        else -> System.getProperty("os.arch").lowercase()
    }
    "$system-$arch"
})
val npmDirectory = layout.buildDirectory.dir("npm")
val npmDistribution = layout.buildDirectory.dir("npm-dist")

fun npmPackage(name: String, source: String, extra: Map<String, String> = emptyMap()) = tasks.register<Sync>("npm${name}Package") {
    group = "npm"
    description = "Assembles the npm package $source."
    inputs.property("version", npmVersion)
    inputs.property("tokens", extra)
    from("src/npm/$source") {
        filesMatching("package.json") {
            filter<ReplaceTokens>("tokens" to mapOf("VERSION" to npmVersion.get()) + extra)
        }
    }
    into(npmDirectory.map { it.dir(source) })
}

val npmCliPackage = npmPackage("Cli", "cli")
val npmCreatePackage = npmPackage("Create", "create")
val npmPlatformPackage = tasks.register<Sync>("npmPlatformPackage") {
    group = "npm"
    description = "Assembles the npm package of the native command for the platform of -Pnpm.platform."
    val platform = npmPlatform.get()
    val described = npmPlatforms[platform]
        ?: throw GradleException("No npm package of the command is made for $platform: it is one of ${npmPlatforms.keys}")
    val (os, cpu) = platform.split('-')
    inputs.property("version", npmVersion)
    inputs.property("platform", platform)
    from("src/npm/platform") {
        filter<ReplaceTokens>("tokens" to mapOf("VERSION" to npmVersion.get(), "PLATFORM" to platform, "DESCRIPTION" to described, "OS" to os, "CPU" to cpu))
    }
    into("bin") {
        from(tasks.named("nativeCompile")) {
            include("micronaut", "micronaut.exe")
        }
        filePermissions {
            unix("rwxr-xr-x")
        }
    }
    // the jars the command starts in a JVM of their own, beside it as the command looks for them
    into("lib") {
        from(tasks.named("jar"))
        from(configurations.named("runtimeClasspath"))
    }
    into(npmDirectory.map { it.dir("cli-platform") })
    val packaged = npmDirectory.map { it.dir("cli-platform/bin") }
    doLast {
        if (packaged.get().asFile.listFiles().orEmpty().none { it.name == "micronaut" || it.name == "micronaut.exe" }) {
            throw GradleException("nativeCompile built no executable named micronaut for the npm package of the command")
        }
    }
}

// The archives npm publishes, as `npm pack` names them
fun npmArchive(name: String, assembled: TaskProvider<Sync>, archive: Provider<String>) = tasks.register<Tar>("npm${name}Archive") {
    group = "npm"
    compression = Compression.GZIP
    archiveFileName.set(archive)
    destinationDirectory.set(npmDistribution)
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
    into("package") {
        from(assembled) {
            // the executable of the command, and the scripts npm links, as npm pack keeps them
            filesMatching("bin/**") {
                permissions {
                    unix("rwxr-xr-x")
                }
            }
        }
    }
}

val npmArchives = listOf(
    npmArchive("Cli", npmCliPackage, npmVersion.map { "micronaut-projects-cli-$it.tgz" }),
    npmArchive("Create", npmCreatePackage, npmVersion.map { "create-micronaut-$it.tgz" }),
    npmArchive("Platform", npmPlatformPackage, npmVersion.zip(npmPlatform) { version, platform -> "micronaut-projects-cli-$platform-$version.tgz" }),
)
tasks.register("npmPack") {
    group = "npm"
    description = "Packs the npm packages of the command into build/npm-dist."
    dependsOn(npmArchives)
}
