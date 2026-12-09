package com.itpilot.tool;

import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

public final class ToolData {
    private static final Pattern SECRET = Pattern.compile(
            "(?i)\\b(?:sk-(?:proj-)?[a-z0-9_-]{12,}|gh[pousr]_[a-z0-9]{12,}|AKIA[A-Z0-9]{16})\\b"
            + "|(?:bearer\\s+|(?:api[ _-]?key|access[ _-]?token|password|密码|验证码|密钥)\\s*[:=：]\\s*)[^\\s,，;；]+");

    private ToolData() {}

    public static String redact(String text) {
        return SECRET.matcher(text).replaceAll("[已隐藏敏感信息]");
    }

    public static JsonNode redact(JsonNode node) {
        if (node instanceof ObjectNode object) {
            object.properties().forEach(entry -> entry.setValue(redact(entry.getValue())));
        } else if (node instanceof ArrayNode array) {
            for (int i = 0; i < array.size(); i++) array.set(i, redact(array.get(i)));
        } else if (node.isTextual()) {
            return JsonNodeFactory.instance.stringNode(redact(node.stringValue()));
        }
        return node;
    }
}
