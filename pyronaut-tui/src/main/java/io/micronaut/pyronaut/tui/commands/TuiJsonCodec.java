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
package io.micronaut.pyronaut.tui.commands;

import io.micronaut.core.type.Argument;
import io.micronaut.json.JsonMapper;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * JSON parsing and formatting helpers for TUI management endpoints, control panel payloads, and test events.
 */
final class TuiJsonCodec {

    private static final String MANAGEMENT_METHOD_PREFIX = "io.micronaut.management.endpoint.";
    private static final String ROUTES = "routes";
    private static final String SCOPE = "scope";
    private static final String DEFAULT_SCOPE = "default";
    private static final String IMAGE_NAME = "imageName";
    private static final String RESOLVER = "resolver";
    private static final JsonMapper JSON_MAPPER = JsonMapper.createDefault();
    private static final Argument<Map<String, Object>> MAP_ARGUMENT = Argument.mapOf(String.class, Object.class);
    private static final Argument<List<Object>> LIST_ARGUMENT = Argument.listOf(Object.class);

    private TuiJsonCodec() {
    }

    static Map<String, Object> parseObject(String body) {
        if (body == null || body.isBlank()) {
            return Map.of();
        }
        String trimmed = body.trim();
        if (!trimmed.startsWith("{")) {
            return Map.of();
        }
        try {
            Map<String, Object> parsed = JSON_MAPPER.readValue(trimmed, MAP_ARGUMENT);
            return parsed == null ? Map.of() : parsed;
        } catch (IOException | RuntimeException e) {
            return Map.of();
        }
    }

    static List<Object> parseArray(String body) {
        if (body == null || body.isBlank()) {
            return List.of();
        }
        String trimmed = body.trim();
        if (!trimmed.startsWith("[")) {
            return List.of();
        }
        try {
            List<Object> parsed = JSON_MAPPER.readValue(trimmed, LIST_ARGUMENT);
            return parsed == null ? List.of() : parsed;
        } catch (IOException | RuntimeException e) {
            return List.of();
        }
    }

    static String jsonString(Map<?, ?> object, String key) {
        if (object == null || key == null) {
            return null;
        }
        Object value = object.get(key);
        return value instanceof String text ? text : null;
    }

    static String jsonString(String body, String key) {
        return jsonString(parseObject(body), key);
    }

    static long jsonLong(Map<?, ?> object, String key, long fallback) {
        if (object == null || key == null) {
            return fallback;
        }
        Object value = object.get(key);
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String text) {
            try {
                return Long.parseLong(text.trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    static long jsonLong(String body, String key) {
        return jsonLong(parseObject(body), key, -1L);
    }

    static List<String> summarizeArrayPayload(String body, String key) {
        Map<String, Object> root = parseObject(body);
        Object raw = root.get(key);
        if (!(raw instanceof List<?> items) || items.isEmpty()) {
            return List.of();
        }
        List<String> rows = new ArrayList<>(items.size());
        for (Object item : items) {
            if (item instanceof Map<?, ?> map) {
                rows.add(summarizeObject(key, map));
            } else if (item != null) {
                String text = String.valueOf(item).trim();
                if (!text.isEmpty()) {
                    rows.add(text);
                }
            }
        }
        return List.copyOf(rows);
    }

    static List<String> summarizeRoutePayload(String body) {
        String trimmed = body == null ? "" : body.trim();
        if (trimmed.isEmpty()) {
            return List.of();
        }
        if (trimmed.startsWith("[")) {
            return summarizeRouteArray(parseArray(trimmed));
        }
        Map<String, Object> root = parseObject(trimmed);
        if (root.isEmpty()) {
            return List.of();
        }
        Object nestedRoutes = root.get(ROUTES);
        if (nestedRoutes instanceof List<?> list) {
            return summarizeRouteArray(list);
        }
        LinkedHashSet<String> routes = new LinkedHashSet<>();
        for (Map.Entry<String, Object> entry : root.entrySet()) {
            if (entry.getValue() instanceof Map<?, ?> valueMap && isManagementRoute(valueMap)) {
                continue;
            }
            String route = summarizeRouteKey(entry.getKey());
            if (route != null && !route.isBlank() && !isControlPanelRoute(route)) {
                routes.add(route);
            }
        }
        return alignRouteRows(List.copyOf(routes));
    }

    static String firstNonBlank(String value, String fallback) {
        if (value == null || value.isBlank()) {
            return fallback;
        }
        return value;
    }

    private static List<String> summarizeRouteArray(List<?> items) {
        if (items.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> routes = new LinkedHashSet<>();
        for (Object item : items) {
            if (item instanceof Map<?, ?> map) {
                String route = summarizeObject(ROUTES, map);
                if (!isControlPanelRoute(route)) {
                    routes.add(route);
                }
            } else if (item != null) {
                String text = String.valueOf(item).trim();
                if (!text.isEmpty() && !isControlPanelRoute(text)) {
                    routes.add(text);
                }
            }
        }
        return alignRouteRows(List.copyOf(routes));
    }

    private static String summarizeObject(String key, Map<?, ?> object) {
        return switch (key) {
            case ROUTES -> {
                String method = firstNonBlank(jsonString(object, "method"), joinStringArray(object.get("methods")));
                String uri = firstNonBlank(jsonString(object, "uri"), jsonString(object, "path"));
                if (method == null && uri == null) {
                    yield String.valueOf(object);
                }
                if (method == null) {
                    yield uri;
                }
                if (uri == null) {
                    yield method;
                }
                yield method + " " + uri;
            }
            case "containers" -> {
                String name = firstNonBlank(jsonString(object, "name"), "<unknown>");
                String status = firstNonBlank(jsonString(object, "status"), "unknown");
                String image = firstNonBlank(jsonString(object, "image"), "unknown-image");
                String scope = firstNonBlank(jsonString(object, SCOPE), DEFAULT_SCOPE);
                yield name + " [" + status + "] image=" + image + " scope=" + scope;
            }
            case "managedContainers" -> {
                String name = firstNonBlank(jsonString(object, "name"), "<unknown>");
                String id = firstNonBlank(jsonString(object, "id"), "unknown");
                String image = firstNonBlank(jsonString(object, IMAGE_NAME), "unknown-image");
                String scope = firstNonBlank(jsonString(object, SCOPE), DEFAULT_SCOPE);
                yield name + " [running] image=" + image + " scope=" + scope + " id=" + id;
            }
            case "startingContainers" -> {
                String name = firstNonBlank(jsonString(object, "name"), jsonString(object, IMAGE_NAME));
                yield name == null ? "starting" : name + " [starting]";
            }
            case "pullingContainers" -> {
                String name = firstNonBlank(jsonString(object, "name"), jsonString(object, IMAGE_NAME));
                yield name == null ? "pulling" : name + " [pulling]";
            }
            case "properties" -> {
                String keyName = firstNonBlank(jsonString(object, "key"), "<key>");
                String value = firstNonBlank(jsonString(object, "value"), "<value>");
                String resolver = firstNonBlank(jsonString(object, RESOLVER), RESOLVER);
                String scope = firstNonBlank(jsonString(object, SCOPE), DEFAULT_SCOPE);
                yield keyName + "=" + value + " (" + resolver + "/" + scope + ")";
            }
            case "resolvedProperties" -> {
                String keyName = firstNonBlank(jsonString(object, "property"), "<key>");
                String value = firstNonBlank(jsonString(object, "resolvedValue"), "<value>");
                yield keyName + "=" + value;
            }
            case "errors" -> {
                String property = firstNonBlank(jsonString(object, "property"), "<property>");
                String resolver = firstNonBlank(jsonString(object, RESOLVER), RESOLVER);
                String message = jsonString(object, "message");
                if (message == null) {
                    message = firstStackTraceLine(jsonString(object, "stackTrace"));
                }
                message = firstNonBlank(message, "unknown error");
                yield property + " [" + resolver + "] " + message;
            }
            default -> String.valueOf(object);
        };
    }

    private static String joinStringArray(Object raw) {
        if (!(raw instanceof List<?> items) || items.isEmpty()) {
            return null;
        }
        List<String> values = new ArrayList<>(items.size());
        for (Object item : items) {
            if (item instanceof String text) {
                values.add(text);
            }
        }
        return values.isEmpty() ? null : String.join(",", values);
    }

    private static String firstStackTraceLine(String stackTrace) {
        if (stackTrace == null || stackTrace.isBlank()) {
            return null;
        }
        int newline = stackTrace.indexOf('\n');
        return newline < 0 ? stackTrace.trim() : stackTrace.substring(0, newline).trim();
    }

    private static String summarizeRouteKey(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        String method = extractBracketedValue(key, "method=[");
        String uri = null;
        int uriStart = key.indexOf("{[");
        if (uriStart >= 0) {
            int uriEnd = key.indexOf("]", uriStart + 2);
            if (uriEnd > uriStart + 2) {
                uri = key.substring(uriStart + 1, uriEnd + 1);
            }
        }
        if (uri != null && uri.startsWith("[") && uri.endsWith("]")) {
            uri = uri.substring(1, uri.length() - 1);
        }
        if (method == null && uri == null) {
            return null;
        }
        if (method == null) {
            return uri;
        }
        if (uri == null) {
            return method;
        }
        return method + " " + uri;
    }

    private static String extractBracketedValue(String body, String marker) {
        int start = body.indexOf(marker);
        if (start < 0) {
            return null;
        }
        int valueStart = start + marker.length();
        int valueEnd = body.indexOf(']', valueStart);
        if (valueEnd < 0) {
            return null;
        }
        return body.substring(valueStart, valueEnd);
    }

    private static boolean isManagementRoute(Map<?, ?> routeValue) {
        String method = jsonString(routeValue, "method");
        return method != null && method.contains(MANAGEMENT_METHOD_PREFIX);
    }

    private static boolean isControlPanelRoute(String route) {
        String path = RouteDisplay.parse(route).path;
        return path != null && (path.equals("/control-panel") || path.startsWith("/control-panel/"));
    }

    private static List<String> alignRouteRows(List<String> routes) {
        int width = 0;
        List<RouteDisplay> parsed = new ArrayList<>(routes.size());
        for (String route : routes) {
            RouteDisplay display = RouteDisplay.parse(route);
            parsed.add(display);
            if (display.path != null) {
                width = Math.max(width, display.method.length());
            }
        }
        if (width == 0) {
            return routes;
        }
        List<String> aligned = new ArrayList<>(routes.size());
        for (RouteDisplay display : parsed) {
            aligned.add(display.render(width));
        }
        return List.copyOf(aligned);
    }

    private static final class RouteDisplay {
        private final String original;
        private final String method;
        private final String path;

        private RouteDisplay(String original, String method, String path) {
            this.original = original;
            this.method = method;
            this.path = path;
        }

        private static RouteDisplay parse(String route) {
            if (route == null) {
                return new RouteDisplay("", "", null);
            }
            int firstSpace = route.indexOf(' ');
            if (firstSpace > 0 && firstSpace + 1 < route.length() && route.charAt(firstSpace + 1) == '/') {
                return new RouteDisplay(route, route.substring(0, firstSpace), route.substring(firstSpace + 1));
            }
            return new RouteDisplay(route, route, null);
        }

        private String render(int methodWidth) {
            if (path == null) {
                return original;
            }
            return String.format("%-" + methodWidth + "s %s", method, path);
        }
    }
}
