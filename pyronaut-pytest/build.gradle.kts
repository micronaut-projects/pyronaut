import io.micronaut.pyronaut.gradle.PyenvVersions

plugins {
    id("io.micronaut.build.internal.pyronaut-module")
    id("io.micronaut.build.internal.python")
}

micronautBuild {
    python.testsEnabled.set(true)
}

dependencies {
    implementation(mn.micronaut.core)
    implementation(mn.micronaut.context.python)
    implementation(project(":micronaut-pyronaut-config-model"))
    implementation(project(":micronaut-pyronaut-report"))
    implementation(libs.micronaut.test.core)
    compileOnly(libs.micronaut.data.connection)
    // Observes the application's error logs for test failure reports when Logback is the backend.
    compileOnly(libs.logback.classic)
    implementation(mnTest.junit.platform.engine)
    implementation(mnTest.junit.platform.launcher)
    implementation(mn.graalpy) {
        artifact {
            type = "pom"
        }
    }
    implementation(mn.graalpy.embedding)

    testImplementation(project(":micronaut-pyronaut-requests"))
    testImplementation(libs.logback.classic)
    testImplementation(mn.micronaut.http.server.netty)
    testImplementation(mn.micronaut.management)
    testImplementation(mnTest.junit.platform.engine)
    testImplementation(mnTest.junit.platform.testkit)
    testImplementation(mn.micronaut.inject.python)
    testImplementation(mnTest.junit.jupiter.api)
    testImplementation(mnTest.junit.jupiter.params)
    testImplementation(mnTest.junit.platform.launcher)
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // each test runs pytest in GraalPy contexts of its own, one after another in this JVM: Gradle's default
    // 512m heap runs out (MemoryError, GC overhead limit exceeded) before the module's tests finish
    maxHeapSize = "1g"
    val pyEnv = PyenvVersions.provider(project)
    val vEnv = providers.environmentVariable("VIRTUAL_ENV")
    if (pyEnv.isPresent() && vEnv.isPresent()) {
        println("==================================================================")
        println("= INFO: Python Virtual Env Found. Running tests.                 =")
        println("==================================================================")

//        systemProperty("pytest.src.dir", "src/test/python")
        environment("PYENV_VERSION", pyEnv.get())
        environment("VIRTUAL_ENV", vEnv.get())
    } else {
        println("==================================================================")
        println("= WARNING: Disabling tests because not running under virtual env =")
        println("==================================================================")
        enabled = false
    }
}
