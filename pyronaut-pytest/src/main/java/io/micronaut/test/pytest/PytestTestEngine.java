/*
 * Copyright 2017-2026 original authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.micronaut.test.pytest;

import io.micronaut.context.python.PythonContextRuntime;
import io.micronaut.context.python.GraalPyContextFactory;
import io.micronaut.core.util.StringUtils;
import io.micronaut.test.pytest.discovery.PytestDiscoverySelectorResolver;
import io.micronaut.test.pytest.execution.PytestPreconditionException;
import io.micronaut.test.pytest.execution.PytestTestExecutor;
import org.graalvm.polyglot.Context;
import org.junit.platform.engine.*;
import org.junit.platform.engine.discovery.ClassNameFilter;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.engine.discovery.DirectorySelector;
import org.junit.platform.engine.discovery.FileSelector;
import org.junit.platform.engine.discovery.PackageNameFilter;
import org.junit.platform.engine.discovery.UniqueIdSelector;
import org.junit.platform.engine.support.descriptor.EngineDescriptor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;


/**
 * JUnit 5 TestEngine implementation for running pytest tests using GraalPy.
 * This engine discovers and executes Python tests written with pytest framework.
 */
public class PytestTestEngine implements TestEngine {
 
    public static final String ENGINE_ID = "pyronaut-pytest";
    public static final String TEST_SOURCE_DIR = "pytest.src.dir";
    public static final String TESTS = "pytest.tests";
    public static final String REPORT_DIR = "pytest.report.dir";
    public static final String JUNIT_XML_REPORT = "pytest.report.junit";
    public static final String HTML_REPORT = "pytest.report.html";
    public static final String LAST_NODEID_REPORT = "pytest.report.nodeid";
    public static final String EVENTS_REPORT = "pytest.report.events";
    /**
     * Arguments passed to pytest: those after {@code --} on {@code pyronaut test}, each written as its length in
     * characters, a colon and the argument, so empty and multi-line arguments keep their boundaries
     * ({@code -k ''} is {@code 2:-k0:}).
     */
    public static final String ARGS = "pytest.args";
    private static final Logger LOG = LoggerFactory.getLogger(PytestTestEngine.class);
    private Context context = PythonContextRuntime.isInitialized() && PythonContextRuntime.isReuseContext() ? PythonContextRuntime.getContext() : null;
    private boolean ownsContext;
    private String junitXmlReport;
    private String htmlReport;
    private String lastNodeIdReport;
    private String eventsReport;
    private List<String> pytestArguments = List.of();
 
    /**
     * Reads the arguments of the {@link #ARGS} configuration parameter.
     *
     * @param encoded each argument as its length, a colon and the argument
     * @return the arguments
     * @throws IllegalArgumentException if the value is not in that form
     */
    public static List<String> decodeArguments(String encoded) {
        List<String> arguments = new java.util.ArrayList<>();
        int index = 0;
        while (index < encoded.length()) {
            int colon = encoded.indexOf(':', index);
            if (colon <= index) {
                throw new IllegalArgumentException("Malformed " + ARGS + " value at " + index + ": " + encoded);
            }
            int length;
            try {
                length = Integer.parseInt(encoded, index, colon, 10);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Malformed " + ARGS + " value at " + index + ": " + encoded, e);
            }
            int end = colon + 1 + length;
            if (length < 0 || end > encoded.length()) {
                throw new IllegalArgumentException("Malformed " + ARGS + " value at " + index + ": " + encoded);
            }
            arguments.add(encoded.substring(colon + 1, end));
            index = end;
        }
        return List.copyOf(arguments);
    }

    @Override
    public String getId() {
        return ENGINE_ID;
    }

    @Override
    public TestDescriptor discover(EngineDiscoveryRequest discoveryRequest, UniqueId uniqueId) {
        LOG.debug("Starting test discovery with uniqueId: {}", uniqueId);
        rejectUnsupportedUniqueIdSelectors(discoveryRequest);
        var configurationParameters = discoveryRequest.getConfigurationParameters();
        if (!hasPytestSelection(discoveryRequest)) {
            // Nothing this engine can resolve, such as the class selectors of a Gradle or IDE run that
            // only has the engine on its class path. Bootstrapping would install a JVM-wide reusable
            // context that this engine owns and resets after execution: the reset reloads every
            // module, importlib included, and leaves imports broken for whoever reuses the context.
            LOG.debug("No pytest file or directory selected, skipping pytest discovery");
            return new EngineDescriptor(uniqueId, "Micronaut Pytest Engine");
        }
        if (this.context == null) {
            createGraalPyContext(configurationParameters);
        } else {
            LOG.debug("Using context: {}", this.context);
        }

        var engineDescriptor = new EngineDescriptor(uniqueId, "Micronaut Pytest Engine");
        var selectorResolver = new PytestDiscoverySelectorResolver(context);
        selectorResolver.setTestFilters(PytestTestFilters.from(discoveryRequest.getConfigurationParameters().get(TESTS).orElse(null)));
        this.junitXmlReport = configurationParameters.get(JUNIT_XML_REPORT).orElse(null);
        this.htmlReport = configurationParameters.get(HTML_REPORT).orElse(null);
        this.lastNodeIdReport = configurationParameters.get(LAST_NODEID_REPORT).orElse(null);
        this.eventsReport = configurationParameters.get(EVENTS_REPORT).orElse(null);
        this.pytestArguments = configurationParameters.get(ARGS)
            .map(PytestTestEngine::decodeArguments)
            .orElse(List.of());

        var testSrc = configurationParameters.get(TEST_SOURCE_DIR).orElse(null);
        Path baseDirectory = null;
        var explicitFileSelectors = discoveryRequest.getSelectorsByType(FileSelector.class);
        var explicitDirectorySelectors = discoveryRequest.getSelectorsByType(DirectorySelector.class);
        if (testSrc != null) {
            var srcPath = Paths.get(testSrc);
            if (Files.exists(srcPath)) {
                baseDirectory = srcPath;
                selectorResolver.setBaseDirectory(baseDirectory);
                if (explicitFileSelectors.isEmpty() && explicitDirectorySelectors.isEmpty()) {
                    var directorySelector = DiscoverySelectors.selectDirectory(testSrc);
                    selectorResolver.resolveSelectors(directorySelector, engineDescriptor);
                }
            }
        }

        // Process discovery selectors
        discoveryRequest.getSelectorsByType(DiscoverySelector.class).forEach(selector -> {
            LOG.debug("Processing selector: {}", selector);
            selectorResolver.resolveSelectors(selector, engineDescriptor);
        });

        // Apply filters
        discoveryRequest.getFiltersByType(ClassNameFilter.class).forEach(filter -> {
            LOG.debug("Applying class name filter: {}", filter);
        });
 
        discoveryRequest.getFiltersByType(PackageNameFilter.class).forEach(filter -> {
            LOG.debug("Applying package name filter: {}", filter);
        });


        LOG.debug("Discovery completed. Found {} test descriptors", engineDescriptor.getChildren().size());

        return engineDescriptor;
    }

    static boolean hasPytestSelection(EngineDiscoveryRequest request) {
        if (!request.getSelectorsByType(FileSelector.class).isEmpty()
            || !request.getSelectorsByType(DirectorySelector.class).isEmpty()) {
            return true;
        }
        return request.getConfigurationParameters().get(TEST_SOURCE_DIR)
            .map(Paths::get)
            .filter(Files::exists)
            .isPresent();
    }

    static void rejectUnsupportedUniqueIdSelectors(EngineDiscoveryRequest request) {
        for (UniqueIdSelector selector : request.getSelectorsByType(UniqueIdSelector.class)) {
            String engine = selector.getUniqueId().getEngineId().orElse("");
            if (ENGINE_ID.equals(engine) || "pytest-engine".equals(engine)) {
                throw new IllegalArgumentException("Pytest UniqueId selection is not supported: "
                    + selector.getUniqueId() + ". Select a Python file or directory instead.");
            }
        }
    }

    private void createGraalPyContext(ConfigurationParameters configurationParameters) {
        System.setProperty("org.graalvm.python.vfs.allow_multiple", StringUtils.TRUE);
        System.setProperty("org.graalvm.python.vfs.multiple_vfs_checks_as_warning", StringUtils.TRUE);
        Map<String, String> pythonOptions = new LinkedHashMap<>();
        configurationParameters.keySet().forEach(key -> {
            if (key.startsWith("python.")) {
                configurationParameters.get(key).ifPresent(value -> pythonOptions.put(key, value));
            }
        });
        try {
            this.context = ApplicationGraalPyContextSettings.bootstrapReusableContext(
                PytestTestEngine.class.getClassLoader(),
                pythonOptions,
                GraalPyContextFactory.APPLICATION_MAIN
            );
            this.ownsContext = true;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to initialize GraalPy context: " + e.getMessage(), e);
        }
    }

    @Override
    public void execute(ExecutionRequest request) {
        if (context != null) {
            LOG.debug("Starting test execution");

            var rootDescriptor = request.getRootTestDescriptor();
            var executor = new PytestTestExecutor(
                this.context,
                request.getEngineExecutionListener(),
                junitXmlReport,
                htmlReport,
                lastNodeIdReport,
                eventsReport,
                pytestArguments
            );

            try {
                executor.execute(rootDescriptor);
                LOG.debug("Test execution completed successfully");
            } catch (PytestPreconditionException e) {
                throw e;
            } catch (Exception e) {
                LOG.error("Error during test execution", e);
                throw e;
            } finally {
                try {
                    // A reusable context may be shared with another engine. Resetting it reloads
                    // sys.modules and can invalidate imports needed by the following engine.
                    if (ownsContext) {
                        PythonContextRuntime.resetContext();
                        if (!PythonContextRuntime.isReuseContext()) {
                            context.close();
                            context = null;
                        }
                    }
                } catch (Exception e) {
                    // ignore
                }
            }
        }
    }

    @Override
    public Optional<String> getGroupId() {
        return Optional.of("io.micronaut.pyronaut");
    }

    @Override
    public Optional<String> getArtifactId() {
        return Optional.of("micronaut-pyronaut-pytest");
    }
}
