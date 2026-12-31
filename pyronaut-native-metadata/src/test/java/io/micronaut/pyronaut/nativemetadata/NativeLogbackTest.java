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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
                <appender name="A" class="com.example.Appender"><encoder class="${ENCODER:-com.example.Default}"/><layout class="${LAYOUT}"/></appender>
                <property name="LAYOUT" value="com.example.Late"/>
            </configuration>
            """;
        // as XML, and as the text of what is none
        for (String configuration : List.of(xml, xml.replace("</configuration>", "</configuration"))) {
            assertEquals(List.of("logging/early.xml", "logging/custom.xml", "logging/local.xml", "logging/again.xml"), List.copyOf(NativeLogback.includes(configuration)));
            assertEquals(Set.of("com.example.Appender", "com.example.Encoder", "com.example.Late"), NativeLogback.classes(configuration));
        }
    }

    @Test
    void theVariablesOfATextAreReplacedOnceAndUpToALength() {
        Map<String, String> properties = new HashMap<>(Map.of("A", "a", "SELF", "${SELF}", "KEY", "A"));
        assertEquals("a/a/b/${C}}", LogbackReader.substituted("${A}/${${KEY}}/${B:-b}/${C}}", properties::get));
        assertEquals("${SELF}", LogbackReader.substituted("${SELF}", properties::get));
        assertEquals("a:-", LogbackReader.substituted("${B:-${A}:-}", properties::get));
        assertEquals("a/a/${C}/c}/${B:-a", LogbackReader.substituted("${A:-${B:-b}}/${B:-${A:-x}}/${B:-${C}}/${B:-c}}/${B:-${A}", properties::get));
        // braces that are of no variable end in pairs
        assertEquals("a/logs/{region}.xml/{a}}", LogbackReader.substituted("${A:-logs/{region}.xml}/${B:-logs/{region}.xml}/{${A:-{x}}}}", properties::get));
        assertEquals("{{a}-}", LogbackReader.substituted("${B:-{{${A:-{{}}}}-}}", properties::get));
        assertEquals("$${A}a", LogbackReader.substituted("$${A}${A}", properties::get));
        // a default is not looked at where the property is set
        List<String> asked = new ArrayList<>();
        assertEquals("a-", LogbackReader.substituted("${A:-${B:-${C}}}-", name -> {
            asked.add(name);
            return properties.get(name);
        }));
        assertEquals(List.of("A"), asked);
        assertEquals("$ {A} ${A", LogbackReader.substituted("$ {A} ${A", properties::get));
        assertNull(LogbackReader.substituted(null, properties::get));
        assertNull(LogbackReader.substituted("a".repeat(5000), properties::get));

        // values that double each other, and as deep a nesting and as many comments and words as a file has room for
        StringBuilder doubled = new StringBuilder("<configuration><property name=\"V0\" value=\"0123456789\"/>");
        for (int i = 1; i < 56; i++) {
            doubled.append("<property name=\"V").append(i).append("\" value=\"${V").append(i - 1).append("}${V").append(i - 1).append("}\"/>");
        }
        doubled.append("<include resource=\"${V2}\"/>");
        String tooLong = doubled + "<include resource=\"${V55:-default.xml}\"/></configuration>";
        doubled.append("</configuration>");
        String nested = "<configuration><include resource=\"" + "${A:-".repeat(180_000) + "\"/></configuration>";
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            assertEquals(Set.of("0123456789".repeat(4)), NativeLogback.includes(doubled.toString()));
            assertThrows(IllegalStateException.class, () -> NativeLogback.includes(tooLong));
            assertThrows(IllegalStateException.class, () -> NativeLogback.includes(nested));
            assertEquals(Set.of(), NativeLogback.includes("<!--".repeat(250_000)));
            assertEquals(Set.of(), NativeLogback.includes("a".repeat(1_000_000)));
            assertEquals(Set.of(), NativeLogback.includes("<a a='\" ".repeat(100_000)));
        });
    }

    @Test
    void bothBranchesOfAConditionAreRead() {
        String configuration = """
            <configuration>
                <property name="KEPT" value="kept"/>
                <property name="CFG" value="before.xml"/>
                <if condition='isDefined("PRODUCTION")'>
                    <then>
                        <property name="CFG" value="prod.xml"/>
                        <property name="ENCODER" value="com.example.Prod"/>
                        <include resource="${CFG}"/>
                    </then>
                    <else>
                        <include resource="${CFG}"/>
                        <property name="CFG" value="dev.xml"/>
                    </else>
                </if>
                <include resource="${KEPT}/${CFG}"/>
                <if condition='isDefined("ONLY")'><then><property name="CFG" value="only.xml"/></then></if>
                <include resource="last/${CFG}/${CFG}"/>
                <appender name="A" class="com.example.Appender"><encoder class="${ENCODER:-com.example.Default}"/></appender>
            </configuration>
            """;
        assertEquals(List.of("prod.xml", "before.xml", "kept/prod.xml", "kept/dev.xml",
            "last/prod.xml/prod.xml", "last/dev.xml/dev.xml", "last/only.xml/only.xml"), List.copyOf(NativeLogback.includes(configuration)));
        assertEquals(Set.of("com.example.Appender", "com.example.Prod", "com.example.Default"), NativeLogback.classes(configuration));
        // the text of what is no XML has its conditions as well
        assertEquals(NativeLogback.includes(configuration), NativeLogback.includes(configuration.replace("</configuration>", "</configuration")));
    }

    @Test
    void whatIsIncludedMoreThanOnceIsReadWithThePropertiesOfEachTimeButNotWithinItself() {
        Map<String, String> files = Map.of(
            "logback.xml", """
                <configuration>
                    <if condition="true"><then><property name="CFG" value="one"/></then><else><property name="CFG" value="two"/></else></if>
                    <include resource="common.xml"/>
                    <property name="CFG" value="three"/>
                    <include resource="common.xml"/>
                    <appender name="A" class="com.example.${LAST}"/>
                </configuration>
                """,
            "common.xml", "<included><include resource=\"${CFG}.xml\"/><include resource=\"common.xml\"/></included>",
            "one.xml", "<included><appender class=\"com.example.One\"/><property name=\"LAST\" value=\"First\"/></included>",
            "two.xml", "<included><appender class=\"com.example.Two\"/><include resource=\"logback.xml\"/></included>",
            "three.xml", "<included><appender class=\"com.example.Three\"/></included>");
        List<String> read = new ArrayList<>();
        NativeLogback.Include entry = new NativeLogback.Include(false, "logback.xml");
        Set<String> classes = NativeLogback.<RuntimeException>read(entry, include -> {
            read.add(include.path());
            return files.get(include.path()).getBytes(StandardCharsets.UTF_8);
        }).orElseThrow();
        assertEquals(List.of("logback.xml", "common.xml", "one.xml", "two.xml", "common.xml", "three.xml"), read);
        assertEquals(Set.of("com.example.One", "com.example.Two", "com.example.Three", "com.example.First"), classes);
        assertTrue(NativeLogback.<RuntimeException>read(entry, include -> null).isEmpty());
    }

    @Test
    void conditionsAreReadHoweverManyAndDeepTheyAre() {
        StringBuilder each = new StringBuilder("<configuration>");
        for (int i = 0; i < 500; i++) {
            each.append("<if condition=\"c\"><then><property name=\"P").append(i % 20).append("\" value=\"v").append(i).append("\"/></then></if>");
        }
        each.append("<include resource=\"${P1}.xml\"/>");
        String tooMany = each + "<include resource=\"${P1}/${P2}/${P3}/${P4}/${P5}.xml\"/></configuration>";
        each.append("</configuration>");
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            // the 25 it is set to, and none
            assertEquals(26, NativeLogback.includes(each.toString()).size());
            assertThrows(IllegalStateException.class, () -> NativeLogback.includes(tooMany));
            assertEquals(Set.of("v.xml", "${P}.xml"), NativeLogback.includes(conditionsInOneAnother(32)));
            assertThrows(IllegalStateException.class, () -> NativeLogback.includes(conditionsInOneAnother(5000)));
        });
    }

    private static String conditionsInOneAnother(int depth) {
        return "<configuration>" + "<if condition=\"c\"><then><property name=\"P\" value=\"v\"/>".repeat(depth)
            + "</then></if>".repeat(depth) + "<include resource=\"${P}.xml\"/></configuration>";
    }

    @Test
    void anIncludeThatMayHaveNoPathLeavesThePropertiesAsTheyMayBe() {
        Map<String, String> files = Map.of(
            "logback.xml", """
                <configuration>
                    <property name="KEPT" value="com.example.Before"/>
                    <if condition="c"><then><property name="CFG" value="custom.xml"/></then><else><property name="CFG" value=""/></else></if>
                    <include optional="true" resource="${CFG:-}"/>
                    <appender name="A" class="${KEPT}"><encoder class="${ENCODER:-com.example.DefaultEncoder}"/></appender>
                </configuration>
                """,
            "custom.xml", "<included><property name=\"ENCODER\" value=\"com.example.CustomEncoder\"/><property name=\"KEPT\" value=\"com.example.After\"/></included>");
        assertEquals(Set.of("com.example.Before", "com.example.After", "com.example.CustomEncoder", "com.example.DefaultEncoder"),
            NativeLogback.<RuntimeException>read(new NativeLogback.Include(false, "logback.xml"), include -> files.get(include.path()).getBytes(StandardCharsets.UTF_8)).orElseThrow());
    }

    @Test
    void aConfigurationThatMayNameMoreThanIsReadFailsWhereItNamesAClassOrWhatItIncludes() {
        // a property that may be one of two for each letter
        StringBuilder either = new StringBuilder("<configuration>");
        for (char letter = 'A'; letter <= 'G'; letter++) {
            either.append("<if condition=\"c\"><then><property name=\"").append(letter).append("\" value=\"1\"/></then><else><property name=\"")
                .append(letter).append("\" value=\"2\"/></else></if>");
        }
        String six = "${A}${B}${C}${D}${E}${F}";
        Set<String> paths = NativeLogback.includes(either + "<include resource=\"" + six + ".xml\"/></configuration>");
        assertEquals(64, paths.size());
        assertTrue(paths.contains("222222.xml"));

        IllegalStateException failure = assertThrows(IllegalStateException.class,
            () -> NativeLogback.includes(either + "<include resource=\"" + six + "${G}.xml\"/></configuration>"));
        assertTrue(failure.getMessage().contains(six + "${G}.xml"), failure.getMessage());
        // by way of another property, and for a class
        String all = "<property name=\"ALL\" value=\"" + six + "${G}\"/>";
        assertThrows(IllegalStateException.class, () -> NativeLogback.classes(either + all + "<appender class=\"com.example.C${ALL}\"/></configuration>"));
        // and where a property is one too many to be known
        String properties = IntStream.range(0, 1001).mapToObj(i -> "<property name=\"P" + i + "\" value=\"v\"/>").collect(Collectors.joining());
        assertEquals(Set.of("v.xml"), NativeLogback.includes("<configuration>" + properties + "<include resource=\"${P0}.xml\"/></configuration>"));
        assertThrows(IllegalStateException.class, () -> NativeLogback.includes("<configuration>" + properties + "<include resource=\"${P1000:-x}.xml\"/></configuration>"));

        // unless what it may be is the default of a property that is set
        String unknown = "<property name=\"FALLBACK\" value=\"" + "x".repeat(1025) + "\"/>";
        assertEquals(Set.of("logging.xml"), NativeLogback.includes("<configuration>" + unknown
            + "<property name=\"CFG\" value=\"logging.xml\"/><include resource=\"${CFG:-${FALLBACK}}\"/></configuration>"));
        assertThrows(IllegalStateException.class, () -> NativeLogback.includes("<configuration>" + unknown
            + "<include resource=\"${CFG:-${FALLBACK}}\"/></configuration>"));

        // a default with braces of its own is left out as a whole
        assertEquals(Set.of("com.example.Prod"), NativeLogback.<RuntimeException>read(new NativeLogback.Include(false, "logback.xml"), include -> switch (include.path()) {
            case "logback.xml" -> "<configuration><property name=\"CFG\" value=\"prod.xml\"/><include resource=\"${CFG:-logging/{region}.xml}\"/></configuration>".getBytes(StandardCharsets.UTF_8);
            case "prod.xml" -> "<included><appender name=\"A\" class=\"com.example.Prod\"/></included>".getBytes(StandardCharsets.UTF_8);
            default -> null;
        }).orElseThrow());

        // what names neither may have as many values as there are
        assertEquals(Set.of("com.example.Appender"), NativeLogback.classes(either + all
            + "<property name=\"PATTERN\" value=\"" + "%msg ".repeat(500) + "\"/><appender class=\"com.example.Appender\"><file value=\"${ALL}\"/></appender></configuration>"));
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
