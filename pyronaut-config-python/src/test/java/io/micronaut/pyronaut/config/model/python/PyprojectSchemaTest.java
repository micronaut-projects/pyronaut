package io.micronaut.pyronaut.config.model.python;

import io.micronaut.pyronaut.config.model.ProjectJsonSchemaGenerator;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

class PyprojectSchemaTest {

    private final ProjectJsonSchemaGenerator generator = new ProjectJsonSchemaGenerator();

    @Test
    void generatesStrictPyronautSchemaUsingKebabCaseKeys() {
        String schema = PyprojectSchema.generate(generator);

        assertTrue(schema.contains("\"$schema\": \"http://json-schema.org/draft-07/schema#\""));
        assertTrue(schema.contains("\"test-resources\""));
        assertTrue(schema.contains("\"docker\""));
        assertTrue(schema.contains("\"processor\""));
        assertTrue(schema.contains("\"incremental\""));
        assertTrue(schema.contains("\"python-incremental-mode\""));
        assertTrue(schema.contains("\"daemon\""));
        assertTrue(schema.contains("\"type-check\""));
        assertTrue(schema.contains("\"static-compilation\""));
        assertTrue(schema.contains("\"enum\": [\"off\", \"annotated\", \"all\"]"));
        assertTrue(schema.contains("\"engine\""));
        assertTrue(schema.contains("\"enum\": [\"junit\", \"pytest\", \"both\"]"));
        assertTrue(schema.contains("\"continuous\""));
        assertTrue(schema.contains("\"report-path\""));
        assertTrue(schema.contains("\"enum\": [\"restart\", \"process\"]"));
        assertTrue(schema.contains("\"sources\""));
        assertTrue(schema.contains("\"core\""));
        assertTrue(schema.contains("\"platform\""));
        assertTrue(schema.contains("\"ide-stubs\""));
        assertTrue(schema.contains("\"control-panel\""));
        assertTrue(schema.contains("\"packaging\""));
        assertTrue(schema.contains("\"fat-jar\""));
        assertTrue(schema.contains("\"docker-crema\""));
        assertTrue(schema.contains("\"production-enabled\""));
        assertTrue(schema.contains("\"ide\""));
        assertTrue(schema.contains("\"python-test\""));
        assertTrue(schema.contains("\"test-resources\""));
        assertTrue(schema.contains("\"additional-resources\""));
        assertTrue(schema.contains("\"additional-test-resources\""));
        assertTrue(schema.contains("\"enum\": [\"vscode\", \"pycharm\"]"));
        assertTrue(schema.contains("\"image-name\""));
        assertTrue(schema.contains("\"destination-dir\""));
        assertTrue(schema.contains("\"exclude-patterns\""));
        assertTrue(schema.contains("\"dockerfile-native\""));
        assertTrue(schema.contains("\"static-native-base-image\""));
        assertTrue(schema.contains("\"native-base\""));
        assertTrue(schema.contains("\"base-image\""));
        assertTrue(schema.contains("\"fail-on-not-present\""));
        assertTrue(schema.contains("\"validate-dependency-injection\""));
        assertTrue(schema.contains("\"client-timeout\""));
        assertTrue(schema.contains("\"aot-cache\""));
        assertTrue(schema.contains("\"additionalProperties\": false"));
        assertTrue(schema.contains("\"default\": \"wheel-jvm\""));
        assertTrue(schema.contains("\"enum\": [\"fat-jar\", \"wheel-jvm\", \"wheel-native\", \"wheel-crema\", \"docker-jvm\", \"docker-native\", \"docker-crema\"]"));
        assertTrue(schema.contains("\"default\": \"jvm\""));
        assertTrue(schema.contains("\"enum\": [\"jvm\", \"native\"]"));
    }

    @Test
    void includesPythonEnvironmentSection() {
        String schema = PyprojectSchema.generate(generator);

        assertTrue(schema.contains("\"python\""));
        assertTrue(schema.contains("\"manage-dependencies\""));
    }

    @Test
    void includesHiddenDeprecatedAliasPropertiesForCompatibility() {
        String schema = PyprojectSchema.generate(generator);

        assertTrue(schema.contains("\"testResources\""));
        assertTrue(schema.contains("\"ideStubs\""));
        assertTrue(schema.contains("\"pythonTest\""));
        assertTrue(schema.contains("\"additionalResources\""));
        assertTrue(schema.contains("\"additionalTestResources\""));
        assertTrue(schema.contains("\"failOnNotPresent\""));
        assertTrue(schema.contains("\"imageName\""));
        assertTrue(schema.contains("\"destinationDir\""));
        assertTrue(schema.contains("\"excludePatterns\""));
        assertTrue(schema.contains("\"dockerfileNative\""));
        assertTrue(schema.contains("\"baseImage\""));
        assertTrue(schema.contains("\"aotCache\""));
        assertTrue(schema.contains("\"deprecated\": true"));
        assertTrue(schema.contains("\"x-taplo\""));
        assertTrue(schema.contains("\"hidden\": true"));
    }

    @Test
    void acceptsTheCamelCaseSpellingOfTheDockerAotCache() {
        // tool.pyronaut.build.docker, the only docker object of the schema
        String docker = objectBlock(PyprojectSchema.generate(generator), "docker");

        // the Docker section is strict, so the spelling the CLI reads must be a property of it
        assertTrue(docker.contains("\"additionalProperties\": false"), docker);
        assertTrue(docker.contains("\"aot-cache\""), docker);
        assertTrue(docker.contains("\"aotCache\""), docker);
    }

    /**
     * The JSON object of the first property with the given name, read by matching braces.
     */
    private static String objectBlock(String json, String name) {
        int key = json.indexOf("\"" + name + "\": {");
        assertTrue(key >= 0, "No object " + name);
        int start = json.indexOf('{', key);
        int depth = 0;
        for (int i = start; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}' && --depth == 0) {
                return json.substring(start, i + 1);
            }
        }
        throw new AssertionError("Unbalanced object " + name);
    }

    @Test
    void generatesProjectSchemaDescription() {
        String schema = PyprojectSchema.generateProject(generator);
        assertTrue(schema.contains("Pyronaut project.toml schema"));
        assertTrue(schema.contains("project.toml"));
        assertTrue(schema.contains("\"incremental\""));
    }
}
