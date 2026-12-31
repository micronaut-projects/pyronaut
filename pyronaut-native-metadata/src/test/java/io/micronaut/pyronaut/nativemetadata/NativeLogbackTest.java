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
package io.micronaut.pyronaut.nativemetadata;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NativeLogbackTest {

    @Test
    void theClassesAConfigurationNamesAreFound() {
        String configuration = """
            <configuration>
                <!-- <appender name="OLD" class="com.example.Removed"/> -->
                <appender name="STDOUT" class="ch.qos.logback.core.ConsoleAppender">
                    <encoder>
                        <pattern>%msg%n</pattern>
                    </encoder>
                </appender>
                <appender name="JSON" class='ch.qos.logback.core.ConsoleAppender'>
                    <encoder class="ch.qos.logback.classic.encoder.JsonEncoder"/>
                </appender>
                <appender name="OTHER" class="${APPENDER_CLASS}"/>
                <root level="info"><appender-ref ref="${LOG_APPENDER:-STDOUT}"/></root>
            </configuration>
            """;
        assertEquals(Set.of("ch.qos.logback.core.ConsoleAppender", "ch.qos.logback.classic.encoder.JsonEncoder"), NativeLogback.classes(configuration));
    }

    @Test
    void theResourcesAConfigurationIncludesAreFound() {
        String configuration = """
            <configuration>
                <include resource="logging/appenders.xml"/>
                <include optional="true" resource='/logging/levels.xml' />
                <!-- <include resource="commented.xml"/> -->
                <include file="/etc/app/logback-extra.xml"/>
            </configuration>
            """;
        assertEquals(Set.of("logging/appenders.xml", "logging/levels.xml"), NativeLogback.includes(configuration));
    }

    @Test
    void aConfigurationIsToldByItsName() {
        assertTrue(NativeLogback.isConfiguration("logback.xml"));
        assertTrue(NativeLogback.isConfiguration("config/logback-test.xml"));
        assertFalse(NativeLogback.isConfiguration("application.json"));
        assertFalse(NativeLogback.isConfiguration("logback.properties"));
    }

    @Test
    void theClassesAreMadeAndTheirSettersCalledByReflection() {
        assertEquals("""
            [
              {
                "name": "a.B",
                "allPublicConstructors": true,
                "allPublicMethods": true
              },
              {
                "name": "c.D$E",
                "allPublicConstructors": true,
                "allPublicMethods": true
              }
            ]
            """, NativeLogback.configuration(List.of("a.B", "c.D$E")));
    }

    @Test
    void extractsConverterClassPlaceholderDefaultRelativeIncludeFileAndReachabilityMetadata() {
        String xml = """
            <configuration>
                <conversionRule conversionWord="custom" converterClass="com.example.CustomConverter"/>
                <appender name="DEF" class="${APPENDER_CLASS:-com.example.DefaultAppender}"/>
                <include file="logging/local.xml"/>
                <include file="../escape.xml"/>
            </configuration>
            """;
        assertEquals(Set.of("com.example.CustomConverter", "com.example.DefaultAppender"), NativeLogback.classes(xml));
        assertEquals(Set.of("logging/local.xml"), NativeLogback.includes(xml));
        String v1 = NativeLogback.reachabilityMetadataConfiguration(List.of("com.example.CustomConverter"));
        assertTrue(v1.contains("\"reflection\"") && v1.contains("\"type\": \"com.example.CustomConverter\""), v1);
    }
    @Test
    void aConfigurationInUtf16IsReadByTheEncodingItsBytesSayAndEachIncludeKeepsItsKind() {
        String xml = """
            <?xml version="1.0" encoding="UTF-16"?>
            <configuration>
                <appender name="JSON" class="ch.qos.logback.core.ConsoleAppender">
                    <encoder class="ch.qos.logback.classic.encoder.JsonEncoder"/>
                </appender>
                <include resource="logging/appenders.xml"/>
                <include file="logging/appenders.xml"/>
            </configuration>
            """;
        // UTF-16 with its byte-order mark, which no reader of UTF-8 takes for XML
        byte[] utf16 = xml.getBytes(java.nio.charset.StandardCharsets.UTF_16);
        NativeLogback.Configuration read = NativeLogback.read(utf16);
        assertEquals(Set.of("ch.qos.logback.core.ConsoleAppender", "ch.qos.logback.classic.encoder.JsonEncoder"), read.classes());
        assertEquals(List.of(new NativeLogback.Include(false, "logging/appenders.xml"), new NativeLogback.Include(true, "logging/appenders.xml")),
            List.copyOf(read.includes()));
    }

    @Test
    void whatIsNoXmlIsReadAsTextAsFarAsItGoes() {
        // an unclosed element, and a file Logback is given by a placeholder it fills in: no XML reader takes either
        String text = """
            <configuration>
                <!-- <appender name="OLD" class="com.example.Removed"/> -->
                <appender name="A" class="com.example.Appender">
                    <encoder class='${ENCODER:-com.example.Encoder}'/>
                <include resource="logging/appenders.xml"/>
                <include optional="true" file='logging/local.xml'/>
                <include file="/etc/logback.xml"/>
            </configuration
            """;

        NativeLogback.Configuration read = NativeLogback.read(text.getBytes(StandardCharsets.UTF_8));

        assertEquals(Set.of("com.example.Appender", "com.example.Encoder"), read.classes());
        assertEquals(List.of(new NativeLogback.Include(false, "logging/appenders.xml"), new NativeLogback.Include(true, "logging/local.xml")),
            List.copyOf(read.includes()));
    }

    @Test
    void anIncludedFileIsOneRelativeToTheDirectoryOfTheApplicationAndInIt() {
        String xml = """
            <configuration>
                <include file="logging/local.xml"/>
                <include file="logging\\windows.xml"/>
                <include file="  "/>
                <include file="C:/logback.xml"/>
                <include file="c:logback.xml"/>
                <include file="file://host/logback.xml"/>
                <include file=".."/>
                <include file="logging/../../outside.xml"/>
                <include resource="../outside.xml"/>
                <include resource="logging/../../outside.xml"/>
                <include resource="/"/>
                <include resource="//logging/levels.xml"/>
            </configuration>
            """;

        assertEquals(List.of("logging/local.xml", "logging/windows.xml", "logging/levels.xml"), List.copyOf(NativeLogback.includes(xml)));
    }

    @Test
    void aPathWithAVariableIsTheOneOfItsDefault() {
        String xml = """
            <configuration>
                <include resource="${LOG_CONFIG:-logging/default.xml}"/>
                <include resource="${LOG_DIRECTORY:-logging}/${LOG_FILE:-${LOG_NAME:-levels}.xml}"/>
                <include file="${LOG_LOCAL:-logging/local.xml}"/>
                <include file="${LOG_SYSTEM:-/etc/logback.xml}"/>
                <include resource="${LOG_NONE:-}"/>
                <include resource="${LOG_UNSET}"/>
            </configuration>
            """;

        assertEquals(List.of("logging/default.xml", "logging/levels.xml", "logging/local.xml", "${LOG_UNSET}"), List.copyOf(NativeLogback.includes(xml)));
    }

    @Test
    void aVariableIsThePropertyThatIsDefinedBeforeIt() {
        String xml = """
            <configuration>
                <include resource="${CFG:-logging/early.xml}"/>
                <property name="DIR" value=" logging "/>
                <variable name="CFG" value="${DIR}/custom.xml"/>
                <property name="ENCODER" value="com.example.Encoder"/>
                <property name="OTHERS" resource="others.properties"/>
                <include resource="${CFG:-logging/default.xml}"/>
                <include file="${DIR:-other}/${NAME:-local}.xml"/>
                <property name="CFG" value="logging/again.xml"/>
                <include resource="${CFG}"/>
                <appender name="A" class="com.example.Appender"><encoder class="${ENCODER:-com.example.Default}"/></appender>
            </configuration>
            """;
        // as XML, and as the text of what is none
        for (String configuration : List.of(xml, xml.replace("</configuration>", "</configuration"))) {
            assertEquals(List.of("logging/early.xml", "logging/custom.xml", "logging/local.xml", "logging/again.xml"), List.copyOf(NativeLogback.includes(configuration)));
            assertEquals(Set.of("com.example.Appender", "com.example.Encoder"), NativeLogback.classes(configuration));
        }
    }

    @Test
    void theVariablesOfATextAreReplacedOnceAndUpToALength() {
        Map<String, String> properties = new HashMap<>(Map.of("A", "a", "SELF", "${SELF}", "KEY", "A"));
        assertEquals("a/a/b/${C}}", NativeLogback.substituted("${A}/${${KEY}}/${B:-b}/${C}}", properties));
        assertEquals("${SELF}", NativeLogback.substituted("${SELF}", properties));
        assertEquals("a:-", NativeLogback.substituted("${B:-${A}:-}", properties));
        assertEquals("$ {A} ${A", NativeLogback.substituted("$ {A} ${A", properties));
        assertNull(NativeLogback.substituted(null, properties));
        assertNull(NativeLogback.substituted("a".repeat(5000), properties));

        // values that double each other, and as deep a nesting and as many comments and words as a file has room for
        StringBuilder doubled = new StringBuilder("<configuration><property name=\"V0\" value=\"0123456789\"/>");
        for (int i = 1; i < 60; i++) {
            doubled.append("<property name=\"V").append(i).append("\" value=\"${V").append(i - 1).append("}${V").append(i - 1).append("}\"/>");
        }
        doubled.append("<include resource=\"${V59}\"/><include resource=\"${V2}\"/></configuration>");
        String nested = "<configuration><include resource=\"" + "${A:-".repeat(180_000) + "\"/></configuration>";
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            assertEquals(List.of("${V59}", "0123456789".repeat(4)), List.copyOf(NativeLogback.includes(doubled.toString())));
            assertEquals(Set.of(), NativeLogback.includes(nested));
            assertEquals(Set.of(), NativeLogback.includes("<!--".repeat(250_000)));
            assertEquals(Set.of(), NativeLogback.includes("a".repeat(1_000_000)));
            assertEquals(Set.of(), NativeLogback.includes("<a a='\" ".repeat(100_000)));
        });
    }

    @Test
    void aNameNoPathCanHaveIsNoFileThatIsIncluded() {
        // no XML has the character, so the text is read as Logback's own
        byte[] configuration = "<configuration><include file=\"logging/a\u0000b.xml\"/></configuration>".getBytes(StandardCharsets.UTF_8);

        assertEquals(Set.of(), NativeLogback.read(configuration).includes());
    }

    @Test
    void aNameOfAClassIsWrittenAsJsonHasIt() {
        assertEquals("""
            [
              {
                "name": "a\\\"\\\\\\b\\f\\n\\r\\t\\u0001",
                "allPublicConstructors": true,
                "allPublicMethods": true
              }
            ]
            """, NativeLogback.configuration(List.of("a\"\\\b\f\n\r\t\u0001")));
        assertEquals("""
            {
              "reflection": [
              ]
            }
            """, NativeLogback.reachabilityMetadataConfiguration(List.of()));
    }
}
