plugins {
    id("io.micronaut.build.internal.pyronaut-module")
}

// What Python brings to the project model: the pyproject.toml and the project.toml a Python project is described in,
// the settings such a project has beside those every project has, and the schema of both files. The modules of
// Pyronaut that read a project are built on it. The model itself knows no language, so the command of another
// language is built on the model alone and has nothing of this module on its class path.
dependencies {
    api(project(":micronaut-pyronaut-config-model"))

    testImplementation(mn.micronaut.json.core)
    testImplementation(mnTest.junit.jupiter.api)
    testImplementation(mnTest.junit.jupiter.engine)
}
