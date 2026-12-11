package io.micronaut.pyronaut.run;

import io.micronaut.pyronaut.config.model.PyprojectModel;
import io.micronaut.pyronaut.config.model.PyprojectModelReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PyronautRunDevelopmentRuntimeTest {

    @TempDir
    Path project;

    @Test
    void theDevelopmentRuntimeIsOffUnlessTheCliAsksForIt() {
        assertNull(System.getProperty("pyronaut.dev.reload"));
        assertNull(PyronautRunMain.developmentRuntime());
    }

    @Test
    void theDevelopmentRuntimeNeedsMicronautDevAndPyronautDevOnTheClasspath() {
        System.setProperty("pyronaut.dev.reload", "true");
        try {
            assertTrue(PyronautRunMain.isDevelopmentRuntimeRequested());
            IllegalStateException error = assertThrows(IllegalStateException.class, PyronautRunMain::developmentRuntime);
            assertTrue(error.getMessage().contains("tool.pyronaut.dev.reload = \"process\""), error.getMessage());
        } finally {
            System.clearProperty("pyronaut.dev.reload");
        }
    }

    @Test
    void aProjectStartsInTheDevelopmentRuntimeWhichStartsEachGenerationAsTheRunCommandDoes() throws Exception {
        Files.writeString(project.resolve("pyproject.toml"), """
            [project]
            name = "demo"
            version = "1.0.0"
            """);
        Path classes = Files.createDirectories(project.resolve("__pyronaut__/classes"));
        PyprojectModel model = new PyprojectModelReader().readFile(project.resolve("pyproject.toml"));
        List<Path> started = new ArrayList<>();
        List<List<String>> developmentArgs = new ArrayList<>();
        PyronautRunMain runMain = new PyronautRunMain(new PyprojectModelReader(), classLoader -> { }, (classesDir, args) -> {
            started.add(classesDir);
            return true;
        }) {
            @Override
            protected DevelopmentRuntime createDevelopmentRuntime() {
                return (root, layout, projectModel, appArgs, launcher) -> {
                    developmentArgs.add(appArgs);
                    assertTrue(launcher.call());
                };
            }
        };

        boolean block = runMain.launch(project, new PyronautRunMain.ResolvedProjectLayout(classes, List.of()), model,
            new PyronautRunMain.ApplicationArgs(Boolean.TRUE, List.of("--flag"), false, Map.of()));

        assertTrue(block);
        assertEquals(List.of(List.of("--flag")), developmentArgs);
        assertEquals(List.of(classes), started);
    }
}
