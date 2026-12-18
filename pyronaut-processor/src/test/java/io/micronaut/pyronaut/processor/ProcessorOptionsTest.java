package io.micronaut.pyronaut.processor;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProcessorOptionsTest {
    @Test
    void filtersAndMergesApplicationOptionsAndDisablesOpenApiForTests() throws Exception {
        Path root = Files.createTempDirectory("processor-options");
        Path cache = Files.createDirectories(root.resolve("__pyronaut__"));
        Properties properties = new Properties();
        properties.setProperty("options", "micronaut.openapi.enabled,micronaut.openapi.views.spec,example.option");
        try (var writer = Files.newBufferedWriter(cache.resolve("annotation-processor-options.properties"))) {
            properties.store(writer, "test");
        }
        Path resources = Files.createDirectories(root.resolve("src/main/resources"));
        Files.writeString(resources.resolve("application.toml"), "[micronaut.openapi]\nenabled = false\n[example]\noption = 42\nunrelated = true\n");

        List<String> main = ProcessorOptions.resolve(root, null, List.of(), false);
        List<String> test = ProcessorOptions.resolve(root, null, List.of(), true);
        assertTrue(main.contains("-Amicronaut.openapi.enabled=false"));
        assertTrue(main.contains("-Amicronaut.openapi.views.spec=swagger-ui.enabled=true,redoc.enabled=true"));
        assertTrue(main.contains("-Aexample.option=42"));
        assertTrue(test.contains("-Amicronaut.openapi.enabled=false"));
    }

    @Test
    void emitsTypeCheckingAndStaticCompilationSettingsAsOptions() throws Exception {
        Path root = Files.createTempDirectory("processor-settings");
        List<String> none = ProcessorOptions.resolve(root, null, List.of(), false, ProcessorOptions.ProcessorSettings.DEFAULT);
        assertTrue(none.stream().noneMatch(option -> option.startsWith("-Amicronaut.python.")), none.toString());

        ProcessorOptions.ProcessorSettings settings = new ProcessorOptions.ProcessorSettings("error", "all", root.resolve("reports"), true);
        List<String> main = ProcessorOptions.resolve(root, null, List.of(), false, settings);
        List<String> test = ProcessorOptions.resolve(root, null, List.of(), true, settings);
        assertTrue(main.contains("-Amicronaut.python.typecheck=error"), main.toString());
        assertTrue(main.contains("-Amicronaut.python.compile.static=all"), main.toString());
        assertTrue(main.contains("-Amicronaut.python.compile.static.strict=true"), main.toString());
        assertTrue(main.contains("-Amicronaut.python.compile.static.report=" + root.resolve("reports/main").toAbsolutePath().normalize()), main.toString());
        assertTrue(test.contains("-Amicronaut.python.compile.static.report=" + root.resolve("reports/test").toAbsolutePath().normalize()), test.toString());

        List<String> explicit = ProcessorOptions.resolve(root, null, List.of("-Amicronaut.python.typecheck=warn"), false, settings);
        assertTrue(explicit.contains("-Amicronaut.python.typecheck=warn"), explicit.toString());
        assertTrue(explicit.stream().noneMatch("-Amicronaut.python.typecheck=error"::equals), explicit.toString());
        assertEquals("type-check error · static all (strict)", settings.describe());
        assertNull(ProcessorOptions.ProcessorSettings.DEFAULT.describe());
    }

    @Test
    void namesTheStaticCompilationReportOfEachPassWhenTheModeIsOn() throws Exception {
        Path root = Files.createTempDirectory("processor-options");
        List<String> main = ProcessorOptions.resolve(root, null, List.of("micronaut.python.compile.static=all"), false);
        List<String> test = ProcessorOptions.resolve(root, null, List.of("micronaut.python.compile.static=all"), true);

        assertTrue(main.contains("-Amicronaut.python.compile.static=all"));
        assertEquals(root.resolve("__pyronaut__/reports/static-compilation"), ProcessorOptions.staticCompilationReport(main));
        assertEquals(root.resolve("__pyronaut__/reports/static-compilation-tests"), ProcessorOptions.staticCompilationReport(test));
    }

    @Test
    void writesNoStaticCompilationReportWhenTheModeIsOffOrUnset() throws Exception {
        Path root = Files.createTempDirectory("processor-options");
        List<String> off = ProcessorOptions.resolve(root, null, List.of("micronaut.python.compile.static=off"), false);
        List<String> unset = ProcessorOptions.resolve(root, null, List.of(), false);

        assertNull(ProcessorOptions.staticCompilationReport(off));
        assertNull(ProcessorOptions.staticCompilationReport(unset));
        assertFalse(unset.stream().anyMatch(option -> option.startsWith("-Amicronaut.python.compile.static.report=")));
    }

    @Test
    void keepsTheStaticCompilationReportDirectoryTheOptionsName() throws Exception {
        Path root = Files.createTempDirectory("processor-options");
        Path elsewhere = root.resolve("build/decisions");
        List<String> main = ProcessorOptions.resolve(root, null,
            List.of("-Amicronaut.python.compile.static=annotated", "-Amicronaut.python.compile.static.report=" + elsewhere), false);

        assertEquals(elsewhere, ProcessorOptions.staticCompilationReport(main));
        assertEquals(1, main.stream().filter(option -> option.startsWith("-Amicronaut.python.compile.static.report=")).count());
    }

    @Test
    void aSettingSwitchedOffClearsTheApplicationConfigurationButNotAnExplicitOption() throws Exception {
        Path root = Files.createTempDirectory("processor-settings-off");
        Path cache = Files.createDirectories(root.resolve("__pyronaut__"));
        Files.writeString(cache.resolve("annotation-processor-options.properties"),
            "options=micronaut.python.typecheck,micronaut.python.compile.static,micronaut.python.compile.static.strict\n");
        Path resources = Files.createDirectories(root.resolve("src/main/resources"));
        Files.writeString(resources.resolve("application.toml"),
            "[micronaut.python]\ntypecheck = \"error\"\n[micronaut.python.compile]\nstatic = \"all\"\n");

        List<String> unset = ProcessorOptions.resolve(root, null, List.of(), false, ProcessorOptions.ProcessorSettings.DEFAULT);
        assertTrue(unset.contains("-Amicronaut.python.typecheck=error"), unset.toString());
        assertTrue(unset.contains("-Amicronaut.python.compile.static=all"), unset.toString());

        ProcessorOptions.ProcessorSettings off = new ProcessorOptions.ProcessorSettings("off", "off", null, false, true, true);
        List<String> switchedOff = ProcessorOptions.resolve(root, null, List.of(), false, off);
        assertTrue(switchedOff.stream().noneMatch(option -> option.startsWith("-Amicronaut.python.")), switchedOff.toString());

        List<String> explicit = ProcessorOptions.resolve(root, null, List.of("micronaut.python.typecheck=warn"), false, off);
        assertTrue(explicit.contains("-Amicronaut.python.typecheck=warn"), explicit.toString());
        assertTrue(explicit.stream().noneMatch(option -> option.startsWith("-Amicronaut.python.compile.")), explicit.toString());
    }

    @Test
    void aPassReportsTheSettingsOfItsFinalOptions() throws Exception {
        Path root = Files.createTempDirectory("processor-settings-pass");
        ProcessorOptions.ProcessorSettings settings = new ProcessorOptions.ProcessorSettings("warn", "annotated", root.resolve("reports"), false);
        Path override = root.resolve("elsewhere").toAbsolutePath().normalize();
        List<String> main = ProcessorOptions.resolve(root, null, List.of(
            "micronaut.python.compile.static.report=" + override, "micronaut.python.typecheck=error"), false, settings);

        ProcessorOptions.ProcessorSettings pass = ProcessorOptions.ProcessorSettings.ofPass(main);
        assertEquals(override, pass.passReportDirectory());
        assertEquals("type-check error · static annotated", pass.describe());
        assertNull(ProcessorOptions.ProcessorSettings.ofPass(List.of("-Aexample=1")).passReportDirectory());
        assertNull(ProcessorOptions.ProcessorSettings.ofPass(List.of("-Aexample=1")).describe());
    }

    @Test
    void passesOnExplicitOptionsWithoutAValueAndDropsOpenApiOptionsNoVisitorSupports() throws Exception {
        Path root = Files.createTempDirectory("processor-options");
        Path cache = Files.createDirectories(root.resolve("__pyronaut__"));
        Files.writeString(cache.resolve("annotation-processor-options.properties"), "options=micronaut.openapi.views.spec\n");

        List<String> options = ProcessorOptions.resolve(root, null, List.of(
            "-Araw", "plain", "=novalue", "name=first", "-Aname=last", "micronaut.openapi.target.file=dropped", "micronaut.openapi.views.spec=kept"), false);

        assertEquals(List.of("-Araw", "plain", "=novalue", "-Amicronaut.openapi.views.spec=kept", "-Aname=last"), options);
    }

    @Test
    void theTestPassRewritesAssertionsWithThePytestOfTheProjectVenv() throws Exception {
        Path root = Files.createTempDirectory("processor-pytest");
        Path sitePackages = Files.createDirectories(root.resolve(".venv/lib/python3.13/site-packages/_pytest")).getParent();
        Path other = Files.createDirectories(root.resolve("other/lib/python3.13/site-packages/_pytest")).getParent();
        Map<String, String> environment = Map.of("VIRTUAL_ENV", other.getParent().getParent().getParent().toString());

        List<String> test = ProcessorOptions.resolve(root, null, List.of(), true, ProcessorOptions.ProcessorSettings.DEFAULT, environment);
        List<String> main = ProcessorOptions.resolve(root, null, List.of(), false, ProcessorOptions.ProcessorSettings.DEFAULT, environment);

        assertTrue(test.contains("-Amicronaut.python.pytest.path=" + sitePackages.toAbsolutePath()), test.toString());
        assertTrue(main.stream().noneMatch(option -> option.startsWith("-Amicronaut.python.pytest.path=")), main.toString());
    }

    @Test
    void withoutAProjectVenvThePytestOfTheActiveVenvIsUsed() throws Exception {
        Path root = Files.createTempDirectory("processor-pytest");
        Path venv = Files.createTempDirectory("active-venv");
        Path sitePackages = Files.createDirectories(venv.resolve("Lib/site-packages/_pytest")).getParent();

        assertEquals(Optional.of(sitePackages.toAbsolutePath()), ProcessorOptions.pytestSitePackages(root, Map.of("VIRTUAL_ENV", venv.toString())));
        assertEquals(Optional.empty(), ProcessorOptions.pytestSitePackages(root, Map.of()));
    }

    @Test
    void aVenvWithoutPytestOrAnExplicitPathLeavesTheOptionAlone() throws Exception {
        Path root = Files.createTempDirectory("processor-pytest");
        Files.createDirectories(root.resolve(".venv/lib/python3.13/site-packages"));
        Path active = Files.createDirectories(Files.createTempDirectory("active-venv").resolve("lib/python3.13/site-packages/_pytest"));
        Map<String, String> environment = Map.of("VIRTUAL_ENV", active.getParent().getParent().getParent().getParent().toString());

        // The project's venv, which the tests run with, decides even when another venv is active
        assertEquals(Optional.empty(), ProcessorOptions.pytestSitePackages(root, environment));
        List<String> explicit = ProcessorOptions.resolve(root, null, List.of("-Amicronaut.python.pytest.path=/opt/pytest"), true,
            ProcessorOptions.ProcessorSettings.DEFAULT, environment);
        assertTrue(explicit.contains("-Amicronaut.python.pytest.path=/opt/pytest"), explicit.toString());
    }
}
