/*
 * Copyright 2025 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.usage;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.Map;

/** OTLP/HTTP JSON attribute lists, flattened to strings, and the scalar conversions usage needs. */
final class OtlpAttributes {

    private OtlpAttributes() { }

    /**
     * {@code [{key, value: {stringValue|intValue|doubleValue|boolValue}}]} as key to text. OTLP
     * JSON carries int64 as a string, so every scalar kind reads back through {@code asText()}.
     */
    static Map<String, String> flatten(JsonNode attributes) {
        Map<String, String> out = new HashMap<>();
        if (attributes == null || !attributes.isArray()) return out;
        for (JsonNode attribute : attributes) {
            String key = attribute.path("key").asText("");
            if (key.isEmpty()) continue;
            JsonNode value = attribute.get("value");
            if (value == null || !value.isObject()) continue;
            for (String kind : new String[]{"stringValue", "intValue", "doubleValue", "boolValue"}) {
                JsonNode scalar = value.get(kind);
                if (scalar != null && !scalar.isNull() && !scalar.isContainerNode()) {
                    out.put(key, scalar.asText());
                    break;
                }
            }
        }
        return out;
    }

    /** A non-negative count; accepts an int64 string or a fractional number text. Unparseable is 0. */
    static long toLong(String text) {
        if (text == null || text.isBlank()) return 0;
        String s = text.strip();
        try {
            return Math.max(0, Long.parseLong(s));
        } catch (NumberFormatException integer) {
            try {
                return Math.max(0, Math.round(Double.parseDouble(s)));
            } catch (NumberFormatException notNumber) {
                return 0;
            }
        }
    }

    /** A USD amount, or null when the text is absent or not a finite number. */
    static Double toDouble(String text) {
        if (text == null || text.isBlank()) return null;
        try {
            double value = Double.parseDouble(text.strip());
            return Double.isFinite(value) ? value : null;
        } catch (NumberFormatException notNumber) {
            return null;
        }
    }
}
