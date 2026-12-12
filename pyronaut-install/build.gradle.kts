plugins {
    id("io.micronaut.build.internal.pyronaut-module")
    id("application")
}

dependencies {
    api(project(":micronaut-pyronaut-build-annotations"))
    annotationProcessor(mn.micronaut.inject.java)
    annotationProcessor(mnPicocli.picocli.codegen)

    implementation(project(":micronaut-pyronaut-config-model"))

    implementation(project(":micronaut-pyronaut-config-python"))
    // the resolver and the lock, which serve every language
    api(project(":micronaut-pyronaut-resolve"))
    // the curated modules (from pyronaut import http, ...) the editor stubs describe
    implementation(project(":micronaut-pyronaut-imports"))
    implementation(project(":micronaut-pyronaut-direct-source"))
    implementation(mnSerde.micronaut.serde.jackson)
    implementation(mnPicocli.picocli)

    implementation(libs.micronaut.test.resources.build.tools)
    implementation(libs.micronaut.test.resources.core)
    implementation(libs.javaparser.core)

    implementation(project(":micronaut-pyronaut-logback"))

    testImplementation(mnTest.junit.jupiter.api)
    testImplementation(mnTest.junit.jupiter.engine)
    testImplementation(libs.maven.resolver.supplier.mvn3) {
        exclude(group = "org.apache.maven.resolver", module = "maven-resolver-transport-apache")
    }
    testImplementation(libs.maven.resolver.transport.file)
    testImplementation(libs.networknt.json.schema.validator)
}

application {
    mainClass = "io.micronaut.pyronaut.install.PyronautInstallMain"
}

tasks {
    startScripts {
        applicationName = "pyronaut-install"
    }
    test {
        // A core snapshot makes the resolver look in Central snapshots as well, and the tests resolve their
        // fixtures from the repositories they create
        systemProperty("pyronaut.sonatype.snapshots.enabled", "false")
        if (gradle.extra.has("pyronaut.micronaut.core.checkout")) {
            // direct sources resolve the tool's core, built from source and published to Maven local
            dependsOn(":micronaut-pyronaut:prepareSdkMavenLocalEnvironment")
        }
    }

}
