plugins {
    id("io.micronaut.build.internal.pyronaut-module")
}

// Resolves the Maven dependencies of a project of any guest language, and locks them: the resolver, the lock file,
// the repositories, credentials and proxies of the settings, and the verification of what was downloaded. Nothing
// here compiles or runs a language, so nothing of GraalPy is on its class path: the installer of Pyronaut, which
// also reads Python sources and writes editor stubs, is built on it, and so is the command of another language.
dependencies {
    api(project(":micronaut-pyronaut-config-model"))
    implementation(mnSerde.micronaut.serde.jackson)

    api(libs.maven.resolver.api)
    implementation(libs.maven.resolver.util)
    implementation(libs.maven.resolver.impl)
    implementation(libs.maven.resolver.connector.basic)
    implementation(libs.maven.resolver.transport.file)
    implementation(libs.maven.resolver.transport.jdk)
    implementation(libs.maven.resolver.supplier.mvn3) {
        exclude(group = "org.apache.maven.resolver", module = "maven-resolver-transport-apache")
    }
    implementation(libs.micronaut.test.resources.build.tools)
    implementation(libs.micronaut.test.resources.core)
    implementation(libs.micronaut.toml)

    testImplementation(mnTest.junit.jupiter.api)
    testImplementation(mnTest.junit.jupiter.engine)
    testImplementation(mnTest.junit.jupiter.params)
}

tasks.test {
    systemProperty("pyronaut.sonatype.snapshots.enabled", "false")
}
