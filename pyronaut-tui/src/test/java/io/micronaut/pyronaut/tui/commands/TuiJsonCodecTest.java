package io.micronaut.pyronaut.tui.commands;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TuiJsonCodecTest {

    @Test
    void parseObjectReadsAnObjectAndNothingElse() {
        assertEquals(Map.of("status", "UP"), TuiJsonCodec.parseObject(" {\"status\":\"UP\"} "));
        assertTrue(TuiJsonCodec.parseObject(null).isEmpty());
        assertTrue(TuiJsonCodec.parseObject("  ").isEmpty());
        assertTrue(TuiJsonCodec.parseObject("[1,2]").isEmpty());
        assertTrue(TuiJsonCodec.parseObject("{not json").isEmpty());
    }

    @Test
    void parseArrayReadsAnArrayAndNothingElse() {
        assertEquals(List.of("a", "b"), TuiJsonCodec.parseArray("[\"a\",\"b\"]"));
        assertTrue(TuiJsonCodec.parseArray(null).isEmpty());
        assertTrue(TuiJsonCodec.parseArray("").isEmpty());
        assertTrue(TuiJsonCodec.parseArray("{\"a\":1}").isEmpty());
        assertTrue(TuiJsonCodec.parseArray("[1,").isEmpty());
    }

    @Test
    void jsonStringReadsOnlyTextValues() {
        Map<String, Object> object = Map.of("name", "mysql", "port", 3306);
        assertEquals("mysql", TuiJsonCodec.jsonString(object, "name"));
        assertNull(TuiJsonCodec.jsonString(object, "port"));
        assertNull(TuiJsonCodec.jsonString(object, "missing"));
        assertNull(TuiJsonCodec.jsonString((Map<?, ?>) null, "name"));
        assertNull(TuiJsonCodec.jsonString(object, null));
        assertEquals("UP", TuiJsonCodec.jsonString("{\"status\":\"UP\"}", "status"));
    }

    @Test
    void jsonLongReadsNumbersAndNumericText() {
        Map<String, Object> object = Map.of("port", 8080, "text", " 42 ", "bad", "forty", "flag", true);
        assertEquals(8080, TuiJsonCodec.jsonLong(object, "port", -1));
        assertEquals(42, TuiJsonCodec.jsonLong(object, "text", -1));
        assertEquals(-1, TuiJsonCodec.jsonLong(object, "bad", -1));
        assertEquals(-1, TuiJsonCodec.jsonLong(object, "flag", -1));
        assertEquals(7, TuiJsonCodec.jsonLong(null, "port", 7));
        assertEquals(7, TuiJsonCodec.jsonLong(object, null, 7));
        assertEquals(9000, TuiJsonCodec.jsonLong("{\"port\":9000}", "port"));
        assertEquals(-1, TuiJsonCodec.jsonLong("{}", "port"));
    }

    @Test
    void firstNonBlankFallsBackForBlankValues() {
        assertEquals("value", TuiJsonCodec.firstNonBlank("value", "fallback"));
        assertEquals("fallback", TuiJsonCodec.firstNonBlank(" ", "fallback"));
        assertEquals("fallback", TuiJsonCodec.firstNonBlank(null, "fallback"));
    }

    @Test
    void summarizeArrayPayloadDescribesContainersOfEveryKind() {
        assertEquals(
            List.of("mysql [running] image=mysql:8 scope=default", "<unknown> [unknown] image=unknown-image scope=tests"),
            TuiJsonCodec.summarizeArrayPayload("""
                {"containers": [
                  {"name": "mysql", "status": "running", "image": "mysql:8"},
                  {"scope": "tests"}
                ]}""", "containers"));
        assertEquals(
            List.of("db [running] image=postgres:17 scope=default id=abc"),
            TuiJsonCodec.summarizeArrayPayload("""
                {"managedContainers": [{"name": "db", "id": "abc", "imageName": "postgres:17"}]}""", "managedContainers"));
        assertEquals(
            List.of("redis:7 [starting]", "starting"),
            TuiJsonCodec.summarizeArrayPayload("""
                {"startingContainers": [{"imageName": "redis:7"}, {}]}""", "startingContainers"));
        assertEquals(
            List.of("kafka [pulling]", "pulling"),
            TuiJsonCodec.summarizeArrayPayload("""
                {"pullingContainers": [{"name": "kafka"}, {}]}""", "pullingContainers"));
    }

    @Test
    void summarizeArrayPayloadDescribesPropertiesAndErrors() {
        assertEquals(
            List.of("datasources.default.url=jdbc:mysql://localhost/db (mysql/default)", "<key>=<value> (resolver/default)"),
            TuiJsonCodec.summarizeArrayPayload("""
                {"properties": [
                  {"key": "datasources.default.url", "value": "jdbc:mysql://localhost/db", "resolver": "mysql"},
                  {}
                ]}""", "properties"));
        assertEquals(
            List.of("redis.uri=redis://localhost:6379"),
            TuiJsonCodec.summarizeArrayPayload("""
                {"resolvedProperties": [{"property": "redis.uri", "resolvedValue": "redis://localhost:6379"}]}""",
                "resolvedProperties"));
        assertEquals(
            List.of(
                "datasources.default.url [mysql] no docker",
                "<property> [resolver] java.lang.IllegalStateException: boom",
                "<property> [resolver] unknown error"
            ),
            TuiJsonCodec.summarizeArrayPayload("""
                {"errors": [
                  {"property": "datasources.default.url", "resolver": "mysql", "message": "no docker"},
                  {"stackTrace": "java.lang.IllegalStateException: boom\\n\\tat Example.main"},
                  {}
                ]}""", "errors"));
    }

    @Test
    void summarizeArrayPayloadKeepsTextItemsAndSkipsEmptyOnes() {
        assertEquals(
            List.of("one", "2", "{a=b}"),
            TuiJsonCodec.summarizeArrayPayload("{\"other\": [\" one \", \"  \", 2, null, {\"a\": \"b\"}]}", "other"));
        assertTrue(TuiJsonCodec.summarizeArrayPayload("{\"containers\": []}", "containers").isEmpty());
        assertTrue(TuiJsonCodec.summarizeArrayPayload("{\"containers\": \"none\"}", "containers").isEmpty());
        assertTrue(TuiJsonCodec.summarizeArrayPayload("not json", "containers").isEmpty());
    }

    @Test
    void summarizeRoutePayloadAlignsTheRoutesOfAnArrayAndLeavesTheControlPanelOut() {
        List<String> routes = TuiJsonCodec.summarizeRoutePayload("""
            [
              {"method": "GET", "uri": "/books"},
              {"methods": ["POST", "PUT"], "path": "/books/{id}"},
              {"uri": "/health"},
              {"method": "DELETE"},
              {"name": "neither"},
              {"method": "GET", "uri": "/control-panel/beans"},
              "GET /control-panel",
              " PATCH /authors ",
              "",
              null
            ]""");
        assertEquals(List.of(
            "GET      /books",
            "POST,PUT /books/{id}",
            "/health",
            "DELETE",
            "{name=neither}",
            "PATCH    /authors"
        ), routes);
    }

    @Test
    void summarizeRoutePayloadReadsTheRoutesOfAnObject() {
        assertEquals(
            List.of("GET /books"),
            TuiJsonCodec.summarizeRoutePayload("{\"routes\": [{\"method\": \"GET\", \"uri\": \"/books\"}]}"));
        assertTrue(TuiJsonCodec.summarizeRoutePayload("{\"routes\": []}").isEmpty());
    }

    @Test
    void summarizeRoutePayloadReadsTheKeysOfTheRoutesEndpoint() {
        List<String> routes = TuiJsonCodec.summarizeRoutePayload("""
            {
              "{[/books],method=[GET],produces=[application/json]}": {"method": "example.BookController.list()"},
              "{[/books/{id}],method=[DELETE]}": {"method": "example.BookController.delete()"},
              "{[/health],method=[GET]}": {"method": "io.micronaut.management.endpoint.health.HealthEndpoint.getHealth()"},
              "{[/control-panel],method=[GET]}": {"method": "io.micronaut.controlpanel.ui.Index.index()"},
              "{[/only-uri]}": "text",
              "method=[HEAD]": "text",
              "no route": "text"
            }""");
        assertEquals(List.of(
            "GET    /books",
            "DELETE /books/{id}",
            "/only-uri",
            "HEAD"
        ), routes);
    }

    @Test
    void summarizeRoutePayloadOfNothingIsEmpty() {
        assertTrue(TuiJsonCodec.summarizeRoutePayload(null).isEmpty());
        assertTrue(TuiJsonCodec.summarizeRoutePayload("   ").isEmpty());
        assertTrue(TuiJsonCodec.summarizeRoutePayload("[]").isEmpty());
        assertTrue(TuiJsonCodec.summarizeRoutePayload("{}").isEmpty());
        assertEquals(List.of("plain"), TuiJsonCodec.summarizeRoutePayload("[\"plain\"]"));
    }
}
