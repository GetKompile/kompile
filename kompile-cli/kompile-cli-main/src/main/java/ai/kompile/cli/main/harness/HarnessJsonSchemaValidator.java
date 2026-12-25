/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.harness;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lightweight, native-image-friendly JSON extraction and JSON Schema validator for structured
 * agent outputs and {@code json_schema} eval scorers.
 */
public final class HarnessJsonSchemaValidator {

    private static final Pattern FENCED_JSON = Pattern.compile(
            "```(?:json)?\\s*([\\s\\S]*?)\\s*```", Pattern.CASE_INSENSITIVE);

    private HarnessJsonSchemaValidator() {
    }

    /** Extracts a JSON value from raw model text (handles raw JSON or fenced markdown blocks). */
    public static JsonNode extractJson(ObjectMapper mapper, String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String trimmed = text.trim();
        try {
            return mapper.readTree(trimmed);
        } catch (Exception ignored) {
        }
        Matcher matcher = FENCED_JSON.matcher(trimmed);
        while (matcher.find()) {
            String candidate = matcher.group(1).trim();
            try {
                return mapper.readTree(candidate);
            } catch (Exception ignored) {
            }
        }
        int firstBrace = trimmed.indexOf('{');
        int lastBrace = trimmed.lastIndexOf('}');
        if (firstBrace >= 0 && lastBrace > firstBrace) {
            try {
                return mapper.readTree(trimmed.substring(firstBrace, lastBrace + 1));
            } catch (Exception ignored) {
            }
        }
        int firstBracket = trimmed.indexOf('[');
        int lastBracket = trimmed.lastIndexOf(']');
        if (firstBracket >= 0 && lastBracket > firstBracket) {
            try {
                return mapper.readTree(trimmed.substring(firstBracket, lastBracket + 1));
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    /** Validates {@code value} against a JSON Schema subset and returns any violation messages. */
    public static List<String> validate(JsonNode schema, JsonNode value) {
        List<String> errors = new ArrayList<>();
        if (schema == null || !schema.isObject()) {
            return errors;
        }
        validateNode("$", schema, value, errors);
        return errors;
    }

    private static void validateNode(String path, JsonNode schema, JsonNode value, List<String> errors) {
        if (value == null || value.isMissingNode()) {
            errors.add(path + ": missing value");
            return;
        }
        JsonNode typeNode = schema.get("type");
        if (typeNode != null && typeNode.isTextual()) {
            if (!matchesType(typeNode.asText(), value)) {
                errors.add(path + ": expected type '" + typeNode.asText() + "', got " + value.getNodeType());
                return;
            }
        } else if (typeNode != null && typeNode.isArray()) {
            boolean ok = false;
            for (JsonNode t : typeNode) {
                if (t.isTextual() && matchesType(t.asText(), value)) {
                    ok = true;
                    break;
                }
            }
            if (!ok) {
                errors.add(path + ": value did not match any allowed type in " + typeNode);
                return;
            }
        }

        JsonNode enumNode = schema.get("enum");
        if (enumNode != null && enumNode.isArray()) {
            boolean matched = false;
            for (JsonNode candidate : enumNode) {
                if (candidate.equals(value)) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                errors.add(path + ": value " + value + " is not in enum " + enumNode);
            }
        }

        if (value.isObject()) {
            JsonNode required = schema.get("required");
            if (required != null && required.isArray()) {
                for (JsonNode req : required) {
                    String field = req.asText("");
                    if (!field.isEmpty() && (!value.has(field) || value.get(field).isNull())) {
                        errors.add(path + "." + field + ": required field is missing");
                    }
                }
            }
            JsonNode props = schema.get("properties");
            if (props != null && props.isObject()) {
                Iterator<Map.Entry<String, JsonNode>> it = props.fields();
                while (it.hasNext()) {
                    Map.Entry<String, JsonNode> entry = it.next();
                    String key = entry.getKey();
                    if (value.has(key) && !value.get(key).isNull()) {
                        validateNode(path + "." + key, entry.getValue(), value.get(key), errors);
                    }
                }
            }
        } else if (value.isArray()) {
            JsonNode items = schema.get("items");
            if (items != null && items.isObject()) {
                for (int i = 0; i < value.size(); i++) {
                    validateNode(path + "[" + i + "]", items, value.get(i), errors);
                }
            }
        } else if (value.isNumber()) {
            double num = value.asDouble();
            if (schema.has("minimum") && num < schema.get("minimum").asDouble()) {
                errors.add(path + ": " + num + " < minimum " + schema.get("minimum").asDouble());
            }
            if (schema.has("maximum") && num > schema.get("maximum").asDouble()) {
                errors.add(path + ": " + num + " > maximum " + schema.get("maximum").asDouble());
            }
        }
    }

    private static boolean matchesType(String expected, JsonNode value) {
        return switch (expected) {
            case "object" -> value.isObject();
            case "array" -> value.isArray();
            case "string" -> value.isTextual();
            case "boolean" -> value.isBoolean();
            case "integer" -> value.isIntegralNumber();
            case "number" -> value.isNumber();
            case "null" -> value.isNull();
            default -> true;
        };
    }
}
