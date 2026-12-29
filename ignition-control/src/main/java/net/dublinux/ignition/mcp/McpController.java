package net.dublinux.ignition.mcp;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.dublinux.ignition.auth.AppUser;
import net.dublinux.ignition.config.IgnitionProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The Model Context Protocol over streamable HTTP, stateless: one JSON-RPC message per POST, answered with plain
 * JSON. No sessions and no server-sent stream (a GET is 405, which the protocol allows). The only way in is an
 * MCP key in {@code Authorization: Bearer}; a console sign-in counts for nothing here.
 */
@RestController
public class McpController {

    private static final Logger log = LoggerFactory.getLogger(McpController.class);
    private static final List<String> VERSIONS = List.of("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05");

    private final McpKeyService keys;
    private final McpTools tools;
    private final IgnitionProperties props;
    private final net.dublinux.ignition.auth.LoginAudit audit;
    private final JsonMapper json = JsonMapper.builder().build();

    public McpController(McpKeyService keys, McpTools tools, IgnitionProperties props,
                         net.dublinux.ignition.auth.LoginAudit audit) {
        this.audit = audit;
        this.keys = keys;
        this.tools = tools;
        this.props = props;
    }

    @PostMapping(path = "/mcp", produces = "application/json")
    public ResponseEntity<String> handle(@RequestHeader(value = "Authorization", required = false) String authorization,
                                         @RequestHeader(value = "Origin", required = false) String origin,
                                         @RequestBody String body,
                                         jakarta.servlet.http.HttpServletRequest request) {
        if (origin != null && !sameOrigin(origin)) {
            return ResponseEntity.status(403).build();
        }
        String key = authorization != null && authorization.startsWith("Bearer ")
                ? authorization.substring(7).strip() : null;
        AppUser user = keys.authenticate(key).orElse(null);
        if (user == null) {
            // Accepted keys are not recorded: every tool call would be a sign-in. A request with no key is a probe.
            if (key != null) {
                audit.failure("MCP key", keys.ownerOf(key).orElse(null), "key refused", request);
            }
            return ResponseEntity.status(401).header(HttpHeaders.WWW_AUTHENTICATE, "Bearer").build();
        }
        JsonNode msg;
        try {
            msg = json.readTree(body);
        } catch (RuntimeException e) {
            return error(null, -32700, "parse error");
        }
        if (msg == null || !msg.isObject()) {
            return error(null, -32600, "expected one JSON-RPC message");
        }
        JsonNode id = msg.get("id");
        if (id == null) {
            return ResponseEntity.accepted().build(); // a notification: nothing to answer
        }
        JsonNode params = msg.path("params");
        return switch (msg.path("method").asText("")) {
            case "initialize" -> {
                String asked = params.path("protocolVersion").asText("");
                yield result(id, Map.of("protocolVersion", VERSIONS.contains(asked) ? asked : VERSIONS.get(1),
                        "capabilities", Map.of("tools", Map.of(), "prompts", Map.of()),
                        "serverInfo", Map.of("name", "ignition", "version", "1")));
            }
            case "ping" -> result(id, Map.of());
            case "tools/list" -> result(id, Map.of("tools", McpTools.toolsFor(user).stream().map(McpController::schema).toList()));
            case "tools/call" -> result(id, call(user, params));
            case "prompts/list" -> result(id, Map.of("prompts", McpTools.PROMPTS.stream()
                    .map(McpController::schema).toList()));
            case "prompts/get" -> McpTools.PROMPTS.stream()
                    .filter(p -> p.name().equals(params.path("name").asText(""))).findFirst()
                    .map(p -> result(id, Map.of("description", p.description(), "messages", List.of(
                            Map.of("role", "user", "content", Map.of("type", "text", "text", p.textWith(p.argument() == null
                                    ? "" : params.path("arguments").path(p.argument().name()).asText(""))))))))
                    .orElseGet(() -> error(id, -32602, "no such prompt"));
            default -> error(id, -32601, "method not found");
        };
    }

    private static Map<String, Object> schema(McpTools.Prompt prompt) {
        var out = new java.util.LinkedHashMap<String, Object>();
        out.put("name", prompt.name());
        out.put("description", prompt.description());
        if (prompt.argument() != null) {
            out.put("arguments", List.of(Map.of("name", prompt.argument().name(),
                    "description", prompt.argument().description(), "required", false)));
        }
        return out;
    }

    /** A tool that fails answers normally with {@code isError}, so the model sees why. */
    private Map<String, Object> call(AppUser user, JsonNode params) {
        String name = params.path("name").asText("");
        String text;
        boolean failed = true;
        try {
            text = json.writeValueAsString(tools.call(user, name, params.path("arguments")));
            failed = false;
        } catch (McpTools.ToolError | IllegalStateException | IllegalArgumentException e) {
            text = e.getMessage();
        } catch (RuntimeException e) {
            log.warn("MCP tool {} failed", name, e);
            text = name + " failed — see the control-plane log";
        }
        return Map.of("content", List.of(Map.of("type", "text", "text", String.valueOf(text))), "isError", failed);
    }

    private static Map<String, Object> schema(McpTools.Tool tool) {
        Map<String, Object> properties = new LinkedHashMap<>();
        tool.params().forEach(p -> properties.put(p.name(), Map.of("type", p.type(), "description", p.description())));
        return Map.of("name", tool.name(), "description", tool.description(), "inputSchema", Map.of(
                "type", "object", "properties", properties,
                "required", tool.params().stream().filter(p -> !p.optional()).map(McpTools.Param::name).toList()));
    }

    private boolean sameOrigin(String origin) {
        try {
            String own = props.getPublicUrl() == null || props.getPublicUrl().isBlank()
                    ? "https://" + props.getBaseDomain() : props.getPublicUrl();
            return URI.create(own).getAuthority().equalsIgnoreCase(URI.create(origin).getAuthority());
        } catch (RuntimeException e) {
            return false;
        }
    }

    private ResponseEntity<String> result(JsonNode id, Object result) {
        return reply(Map.of("jsonrpc", "2.0", "id", id, "result", result));
    }

    private ResponseEntity<String> error(JsonNode id, int code, String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jsonrpc", "2.0");
        out.put("id", id);
        out.put("error", Map.of("code", code, "message", message));
        return reply(out);
    }

    private ResponseEntity<String> reply(Map<String, Object> message) {
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, "application/json")
                .body(json.writeValueAsString(message));
    }
}
