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

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
}
