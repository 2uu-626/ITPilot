package com.itpilot.mcpserver;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

final class DemoCatalog {
    private static final String DEVICE_ID = "^DEV-[0-9]{4}$";
    private static final String USER_ID = "^USR-[0-9]{4}$";
    private static final String KEYWORD = "^[\\p{L}\\p{M}\\p{N} _.-]{1,60}$";
    private static final List<Map<String, String>> DEVICES = List.of(
            Map.of("deviceId", "DEV-0001", "userId", "USR-0001", "os", "Windows 11", "status", "ONLINE", "site", "HQ"),
            Map.of("deviceId", "DEV-0002", "userId", "USR-0001", "os", "macOS", "status", "OFFLINE", "site", "BRANCH"),
            Map.of("deviceId", "DEV-0003", "userId", "USR-0002", "os", "Windows 11", "status", "ONLINE", "site", "BRANCH"));
    private static final List<Map<String, String>> SERVICES = List.of(
            service("VPN", "DEGRADED", "总部VPN登录间歇失败，网络组正在处理", "INC-0101"),
            service("NETWORK", "OPERATIONAL", "办公网出口连通正常", ""),
            service("DNS", "OPERATIONAL", "内部域名解析正常", ""),
            service("EMAIL", "OPERATIONAL", "邮件收发正常", ""),
            service("SSO", "OPERATIONAL", "单点登录服务正常", ""));
    private static final List<Map<String, String>> HISTORY = List.of(
            Map.of("incidentId", "INC-0101", "title", "VPN登录间歇失败", "service", "VPN",
                    "summary", "VPN网关会话容量不足，需网络管理员排查"),
            Map.of("incidentId", "INC-0087", "title", "内网域名解析失败", "service", "DNS",
                    "summary", "办公网DNS缓存异常，客户端可刷新缓存后重试"),
            Map.of("incidentId", "INC-0074", "title", "分部网络掉线", "service", "NETWORK",
                    "summary", "分部交换机上联端口故障，网络组已切换链路"));

    record Tool(String name, String description, Map<String, Object> inputSchema, Map<String, Boolean> annotations) {}

    private final Map<String, Tool> tools = new LinkedHashMap<>();

    DemoCatalog() {
        add("get_device_info", "Look up a simulated company device by ID, e.g. DEV-0001.", "deviceId", pattern(DEVICE_ID));
        add("list_user_devices", "List devices assigned to a simulated user, e.g. USR-0001.", "userId", pattern(USER_ID));
        add("check_network_status", "Check the simulated company office network service status.");
        add("check_vpn_status", "Check the simulated company VPN service status and active incident.");
        add("check_dns_status", "Check the simulated company DNS resolver service status.");
        add("search_fault_history", "Search simulated IT incidents by a short IT keyword.", "keyword", pattern(KEYWORD));
        add("get_service_status", "Look up a named service in the simulated company IT catalog.", "service",
                Map.of("type", "string", "enum", List.of("VPN", "NETWORK", "DNS", "EMAIL", "SSO")));
    }

    List<Tool> list() { return List.copyOf(tools.values()); }

    Tool tool(String name) { return tools.get(name); }

    Map<String, Object> call(Tool tool, JsonNode args) {
        if (!args.isObject() && !args.isMissingNode()) throw new IllegalArgumentException();
        @SuppressWarnings("unchecked")
        var properties = (Map<String, Map<String, Object>>) tool.inputSchema().get("properties");
        if (args.size() != properties.size()) throw new IllegalArgumentException();
        String argument = "";
        for (var entry : properties.entrySet()) {
            var value = args.path(entry.getKey());
            if (!value.isTextual()) throw new IllegalArgumentException();
            argument = value.asText();
            var rule = entry.getValue();
            if (argument.isBlank() || argument.length() > 60
                    || (rule.containsKey("pattern") && !Pattern.matches((String) rule.get("pattern"), argument))
                    || (rule.containsKey("enum") && !((List<?>) rule.get("enum")).contains(argument))) {
                throw new IllegalArgumentException();
            }
        }
        final String key = argument;
        return switch (tool.name()) {
            case "get_device_info" -> Map.of("dataset", "SIMULATED_COMPANY", "devices",
                    DEVICES.stream().filter(row -> row.get("deviceId").equals(key)).toList());
            case "list_user_devices" -> Map.of("dataset", "SIMULATED_COMPANY", "devices",
                    DEVICES.stream().filter(row -> row.get("userId").equals(key)).toList());
            case "check_network_status" -> status("NETWORK");
            case "check_vpn_status" -> status("VPN");
            case "check_dns_status" -> status("DNS");
            case "search_fault_history" -> Map.of("dataset", "SIMULATED_COMPANY", "incidents",
                    HISTORY.stream().filter(row -> row.values().stream().anyMatch(value ->
                            value.toLowerCase(Locale.ROOT).contains(key.strip().toLowerCase(Locale.ROOT)))).toList());
            case "get_service_status" -> status(key);
            default -> throw new IllegalArgumentException();
        };
    }

    private static Map<String, Object> status(String name) {
        return Map.of("dataset", "SIMULATED_COMPANY", "serviceStatus",
                SERVICES.stream().filter(row -> row.get("service").equals(name)).findFirst().orElseThrow());
    }

    private static Map<String, String> service(String service, String status, String summary, String incidentId) {
        return Map.of("service", service, "status", status, "summary", summary, "incidentId", incidentId);
    }

    private static Map<String, Object> pattern(String pattern) {
        return Map.of("type", "string", "minLength", 1, "maxLength", 60, "pattern", pattern);
    }

    private void add(String name, String description) {
        add(name, description, "", Map.of());
    }

    private void add(String name, String description, String field, Map<String, Object> rule) {
        tools.put(name, new Tool(name, description, Map.of("type", "object", "additionalProperties", false,
                "properties", field.isEmpty() ? Map.of() : Map.of(field, rule),
                "required", field.isEmpty() ? List.of() : List.of(field)),
                Map.of("readOnlyHint", true, "destructiveHint", false, "idempotentHint", true, "openWorldHint", false)));
    }
}
