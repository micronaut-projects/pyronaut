import org.apache.tools.ant.filters.FixCrLfFilter
import org.apache.tools.ant.filters.ReplaceTokens
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

plugins {
    id("io.micronaut.build.internal.pyronaut-module")
    id("application")
    id("org.graalvm.buildtools.native")
}

@CacheableTask
abstract class GenerateCommandVersionsTask : DefaultTask() {
    @get:Input
    abstract val coreVersion: Property<String>

    @get:Input
    abstract val platformVersion: Property<String>

    @get:Input
    abstract val metadataVersion: Property<String>

    @get:Input
    abstract val commandVersion: Property<String>

    // the release of the TypeScript compiler the Micronaut Core above works with, which Core accepts alone
    @get:Input
    abstract val typescriptVersion: Property<String>

    // the package.json of a checkout of Core that is built from source, which pins that compiler
    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val corePackage: RegularFileProperty

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        if (corePackage.isPresent) {
            val pinnedBy = corePackage.get().asFile
            @Suppress("UNCHECKED_CAST")
            val pinned = ((groovy.json.JsonSlurper().parse(pinnedBy) as Map<String, Any?>)["optionalDependencies"] as Map<String, Any?>?)
                ?.filterKeys { it.startsWith("@typescript/typescript-") }?.values?.toSet().orEmpty()
            if (pinned != setOf(typescriptVersion.get())) {
                throw GradleException("pyronaut.typescript.compiler.version is ${typescriptVersion.get()}, and the Micronaut Core at " +
                    "${pinnedBy.parentFile.parentFile.parentFile} works with the TypeScript compiler $pinned: set it to the release Core pins")
            }
        }
        val file = outputDirectory.file("io/micronaut/pyronaut/typescript/CommandVersions.java").get().asFile
        file.parentFile.mkdirs()
        file.writeText(
            "package io.micronaut.pyronaut.typescript;\n\n" +
                "/** The version of this command, the versions of Micronaut it was built with, and the TypeScript compiler that Micronaut works with. Written by the build. */\n" +
                "final class CommandVersions {\n" +
                "    static final String COMMAND = \"${commandVersion.get()}\";\n" +
                "    static final String CORE = \"${coreVersion.get()}\";\n" +
                "    static final String PLATFORM = \"${platformVersion.get()}\";\n" +
                "    static final String REACHABILITY_METADATA = \"${metadataVersion.get()}\";\n" +
                "    static final String TYPESCRIPT = \"${typescriptVersion.get()}\";\n\n" +
                "    private CommandVersions() {\n    }\n}\n",
            Charsets.UTF_8
        )
    }
}

// Runtime jars shipped inside the native npm platform package: only the forked fat-jar builder and dev/test launcher.
val packagedRuntimeLibs = configurations.create("packagedRuntimeLibs") {
    isCanBeConsumed = false
    isCanBeResolved = true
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
    // in a JVM of their own, the launcher itself and what reports the test runs to an editor
    implementation(project(":micronaut-pyronaut-dev-launch"))
    // starts and stops the server of test resources, as the build plugins of Micronaut do
    implementation(libs.micronaut.test.resources.build.tools)

    packagedRuntimeLibs(project(":micronaut-pyronaut-jar-build"))
    packagedRuntimeLibs(project(":micronaut-pyronaut-dev-launch"))

    testImplementation(mnTest.junit.jupiter.api)
    testImplementation(mnTest.junit.jupiter.engine)
}

application {
    mainClass = "io.micronaut.pyronaut.typescript.MicronautMain"
}

val npmVersion = providers.gradleProperty("npm.version")
    .orElse(providers.gradleProperty("projectVersion"))
    .orElse(project.version.toString())

val commandVersions = tasks.register<GenerateCommandVersionsTask>("commandVersions") {
    group = "build"
    description = "Generates the versions of Micronaut and of the command that the command reports."
    coreVersion.set(providers.gradleProperty("pyronaut.micronaut.core.version"))
    platformVersion.set(providers.gradleProperty("pyronaut.micronaut.platform.version"))
    metadataVersion.set(libs.versions.graalvm.reachability.metadata)
    commandVersion.set(npmVersion)
    typescriptVersion.set(providers.gradleProperty("pyronaut.typescript.compiler.version"))
    (gradle.extra.properties["pyronaut.micronaut.core.checkout"] as File?)?.resolve(".github/typescript/package.json")
        ?.takeIf { it.isFile }?.let { corePackage.set(it) }
    outputDirectory.set(layout.buildDirectory.dir("generated/sources/commandVersions"))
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
            // -march=compatibility: the executable is distributed, and starts on any CPU of its architecture, not only
            // on one with the features of the machine that built it, which native-image targets otherwise
            buildArgs.addAll("--no-fallback", "-Os", "--enable-url-protocols=https", "-march=compatibility")
        }
    }
}

// The npm packages of the command: @micronaut-projects/cli, which starts the command of the platform it is installed on,
// @micronaut-projects/cli-<platform>, which has that command and the jars it starts beside it, and create-micronaut, what
// `npm create micronaut` runs. -Pnpm.version names their version, the version of Pyronaut by default, and
// -Pnpm.platform the platform of the package of the command, the one of the machine by default.
// The oldest glibc a Linux package of the command runs with: that of Ubuntu 22.04, which the release builds them on
val linuxGlibcMinimum = "2.35"
val npmPlatforms = mapOf(
    "darwin-arm64" to "macOS on arm64",
    "linux-arm64" to "Linux on arm64",
    "linux-x64" to "Linux on x64",
    "win32-x64" to "Windows on x64",
)
val hostOs = providers.systemProperty("os.name").map { name ->
    val lower = name.lowercase()
    when {
        lower.contains("mac") -> "darwin"
        lower.contains("windows") -> "win32"
        lower.contains("linux") -> "linux"
        // no package is made for another system, which is refused by its name
        else -> lower
    }
}
val hostArch = providers.systemProperty("os.arch").map { arch ->
    when (arch.lowercase()) {
        "aarch64", "arm64" -> "arm64"
        "x86_64", "amd64" -> "x64"
        else -> arch.lowercase()
    }
}
val detectedHostPlatform = hostOs.zip(hostArch) { os, arch -> "$os-$arch" }
val npmPlatform = providers.gradleProperty("npm.platform").orElse(detectedHostPlatform)
val npmDirectory = layout.buildDirectory.dir("npm")
val npmDistribution = layout.buildDirectory.dir("npm-dist")
val licenseFile = rootProject.layout.projectDirectory.file("LICENSE")

fun npmPackage(name: String, source: String, extra: Map<String, String> = emptyMap()) = tasks.register<Sync>("npm${name}Package") {
    group = "npm"
    description = "Assembles the npm package $source."
    inputs.property("version", npmVersion)
    inputs.property("tokens", extra)
    from(licenseFile)
    from("src/npm/$source") {
        filesMatching("package.json") {
            filter<ReplaceTokens>("tokens" to mapOf("VERSION" to npmVersion.get()) + extra)
        }
        filesMatching(listOf("bin/**", "**/*.js", "**/*.mjs", "package.json", "*.md")) {
            filteringCharset = "UTF-8"
            filter<FixCrLfFilter>("eol" to FixCrLfFilter.CrLf.newInstance("lf"))
        }
    }
    into(npmDirectory.map { it.dir(source) })
}

val npmCliPackage = npmPackage("Cli", "cli")
val npmCreatePackage = npmPackage("Create", "create")
val npmPlatformPackage = tasks.register<Sync>("npmPlatformPackage") {
    group = "npm"
    description = "Assembles the npm package of the native command for the platform of -Pnpm.platform."
    val platformProvider = npmPlatform
    val hostOsProvider = hostOs
    val hostArchProvider = hostArch
    inputs.property("version", npmVersion)
    inputs.property("platform", platformProvider)
    doFirst {
        val platform = platformProvider.get()
        if (!npmPlatforms.containsKey(platform)) {
            throw GradleException("No npm package of the command is made for $platform: it is one of ${npmPlatforms.keys}")
        }
        val targetOs = platform.substringBefore('-')
        val currentOs = hostOsProvider.get()
        if (targetOs != currentOs) {
            throw GradleException("Cannot build native npm package for $platform ($targetOs) on host OS $currentOs")
        }
        // native-image builds for the machine it runs on: a package labelled for another CPU would hold this one's command
        val targetCpu = platform.substringAfter('-')
        val currentCpu = hostArchProvider.get()
        if (targetCpu != currentCpu) {
            throw GradleException("Cannot build native npm package for $platform ($targetCpu) on a $currentCpu host: native-image does not cross-compile")
        }
    }
    // a platform no package is made for is refused as the task runs, above, and not as it is configured: listing the
    // tasks, or importing the build into an IDE, on such a machine is no packaging
    val platform = platformProvider.get()
    val described = npmPlatforms[platform] ?: platform
    val os = platform.substringBefore('-')
    val cpu = platform.substringAfter('-')
    // the oldest glibc the command runs with is that of the machine that built it, which the launcher checks
    val libcToken = if (os == "linux") "\n  \"libc\": [\"glibc\"],\n  \"micronaut\": { \"glibc\": \"$linuxGlibcMinimum\" }," else ""
    // Windows on arm64 runs the x64 command, which npm installs there only where the package names that CPU too
    val cpus = if (platform == "win32-x64") listOf("x64", "arm64") else listOf(cpu)
    val cpuToken = cpus.joinToString(", ") { "\"$it\"" }
    from(licenseFile)
    from("src/npm/platform") {
        // the README names the platform too
        filesMatching(listOf("package.json", "README.md")) {
            filter<ReplaceTokens>(
                "tokens" to mapOf(
                    "VERSION" to npmVersion.get(),
                    "PLATFORM" to platform,
                    "DESCRIPTION" to described,
                    "OS" to os,
                    "LIBC" to libcToken,
                    "CPUS" to cpuToken,
                )
            )
        }
        filesMatching(listOf("package.json", "*.md")) {
            filteringCharset = "UTF-8"
            filter<FixCrLfFilter>("eol" to FixCrLfFilter.CrLf.newInstance("lf"))
        }
    }
    into("bin") {
        val binaryName = if (os == "win32") "micronaut.exe" else "micronaut"
        from(tasks.named("nativeCompile")) {
            include(binaryName)
        }
        filePermissions {
            unix("rwxr-xr-x")
        }
    }
    // Minimal jars launched beside the native command (no resolver/Maven/toolchain bloat).
    into("lib") {
        from(packagedRuntimeLibs)
    }
    into(npmDirectory.map { it.dir("cli-platform") })
    val packaged = npmDirectory.map { it.dir("cli-platform/bin") }
    doLast {
        val expected = if (platformProvider.get().startsWith("win32-")) "micronaut.exe" else "micronaut"
        if (packaged.get().asFile.listFiles().orEmpty().none { it.name == expected }) {
            throw GradleException("nativeCompile built no executable named $expected for the npm package of the command")
        }
    }
}

val cleanNpmDist = tasks.register<Delete>("cleanNpmDist") {
    group = "npm"
    description = "Removes previously packed npm archives."
    delete(npmDistribution)
}

// The archives npm publishes, as `npm pack` names them
fun npmArchive(name: String, assembled: TaskProvider<Sync>, archive: Provider<String>) = tasks.register<Tar>("npm${name}Archive") {
    group = "npm"
    description = "Packs the npm package $name as npm pack does."
    dependsOn(cleanNpmDist)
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
// A project created by a published command names the Core of that command, which its `prepare` script resolves with no
// snapshot repository: a release of the command, and a prerelease too, names a released Core. Only a snapshot of the
// command, which is never published, may name a snapshot.
val npmReleaseCheck = tasks.register("npmReleaseCheck") {
    group = "npm"
    description = "Fails where a release version of the npm packages would name a snapshot of Micronaut Core."
    val version = npmVersion
    val core = providers.gradleProperty("pyronaut.micronaut.core.version")
    val platform = providers.gradleProperty("pyronaut.micronaut.platform.version")
    inputs.property("version", version)
    doLast {
        val published = !version.get().endsWith("-SNAPSHOT")
        val snapshots = listOf(core.get(), platform.get()).filter { it.endsWith("-SNAPSHOT") }
        if (published && snapshots.isNotEmpty()) {
            throw GradleException("The npm packages ${version.get()} are published, and would create projects that name $snapshots, " +
                "which npm install cannot resolve: build them with a released Micronaut Core and platform")
        }
    }
}

// before the executable is built, which takes minutes
tasks.named("nativeCompile") {
    mustRunAfter(npmReleaseCheck)
}

tasks.register("npmPack") {
    group = "npm"
    description = "Packs the npm packages of the command into build/npm-dist."
    dependsOn(npmReleaseCheck)
    dependsOn(cleanNpmDist)
    dependsOn(npmArchives)
}
