package net.dublinux.ignition.app;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * What a team's {@code compose.yaml} may say. It runs on the node's own Docker daemon, so this is an allow-list:
 * a key that is not named here fails the deploy. A new key belongs here only if it cannot reach outside the app's
 * own containers, networks and volumes.
 */
final class ComposeRules {

    private static final Set<String> TOP_KEYS = Set.of("name", "version", "services", "volumes", "networks");

    /** Accepted and then thrown away: local-development settings the platform decides for itself. */
    static final List<String> IGNORED_SERVICE_KEYS = List.of("container_name", "cpu_shares", "cpus", "deploy",
            "develop", "env_file", "mem_limit", "mem_reservation", "memswap_limit", "pull_policy");

    private static final Set<String> SERVICE_KEYS = Set.of("build", "cap_drop", "command", "depends_on", "entrypoint",
            "environment", "expose", "extra_hosts", "healthcheck", "hostname", "image", "init", "labels", "networks",
            "platform", "ports", "profiles", "read_only", "restart", "shm_size", "stdin_open", "stop_grace_period",
            "stop_signal", "tmpfs", "tty", "ulimits", "user", "volumes", "working_dir");

    /** The web service's name is a DNS name on the shared network, so it must not be one the platform looks up. */
    private static final Set<String> RESERVED_WEB_NAMES = Set.of("postgres", "ignition-control", "ignition-postgres",
            "traefik", "watchtower", "forgejo", "dind", "runner");

    private static final Pattern PLAIN_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]*");
    private static final Pattern WEB_NAME = Pattern.compile("[a-z0-9][a-z0-9_-]*");
    private static final Pattern VARIABLE = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    private ComposeRules() {
    }

    // --- variables --------------------------------------------------------

    /**
     * Fills in {@code ${VAR}} from the app's own {@code .env} and secrets, and nothing else. Left to Compose, it
     * would be filled from the control plane's environment, which holds the platform's keys.
     */
    static Object interpolate(Object node, Map<String, String> vars) {
        if (node instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, v) -> {
                String key = String.valueOf(k);
                if (key.contains("$")) {
                    throw new ComposeSpecException("'" + key + "': a key can't contain '$'");
                }
                out.put(key, interpolate(v, vars));
            });
            return out;
        }
        if (node instanceof List<?> l) {
            return new ArrayList<>(l.stream().map(v -> interpolate(v, vars)).toList());
        }
        return node instanceof String s ? expand(s, vars) : node;
    }

    private static String expand(String s, Map<String, String> vars) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '$' || i + 1 == s.length()) {
                out.append(c);
                continue;
            }
            char next = s.charAt(i + 1);
            if (next == '$') {
                out.append('$');
                i++;
            } else if (next == '{') {
                int depth = 0;
                int end = i + 1;
                for (; end < s.length(); end++) {
                    if (s.charAt(end) == '{') {
                        depth++;
                    } else if (s.charAt(end) == '}' && --depth == 0) {
                        break;
                    }
                }
                if (end == s.length()) {
                    throw new ComposeSpecException("'" + s + "': '${' is never closed");
                }
                out.append(braced(s.substring(i + 2, end), vars));
                i = end;
            } else {
                var name = VARIABLE.matcher(s).region(i + 1, s.length());
                if (name.lookingAt()) {
                    out.append(vars.getOrDefault(name.group(), ""));
                    i = name.end() - 1;
                } else {
                    out.append(c);
                }
            }
        }
        return out.toString();
    }

    /** {@code NAME}, {@code NAME:-default}, {@code NAME-default}, {@code NAME:?error}, {@code NAME:+other}. */
    private static String braced(String body, Map<String, String> vars) {
        var name = VARIABLE.matcher(body);
        if (!name.lookingAt()) {
            throw new ComposeSpecException("'${" + body + "}' isn't a variable");
        }
        String value = vars.get(name.group());
        String rest = body.substring(name.end());
        if (rest.isEmpty()) {
            return value == null ? "" : value;
        }
        boolean emptyCounts = rest.startsWith(":");
        String op = emptyCounts ? rest.substring(1) : rest;
        boolean set = value != null && !(emptyCounts && value.isEmpty());
        String word = op.isEmpty() ? "" : op.substring(1);
        return switch (op.isEmpty() ? ' ' : op.charAt(0)) {
            case '-' -> set ? value : expand(word, vars);
            case '+' -> set ? expand(word, vars) : "";
            case '?' -> {
                if (!set) {
                    throw new ComposeSpecException("variable " + name.group() + " isn't set in .env or the app's secrets: " + word);
                }
                yield value;
            }
            default -> throw new ComposeSpecException("'${" + body + "}' isn't a variable");
        };
    }

    /** Doubles every {@code $} in the finished file, so Compose takes each value exactly as written. */
    static Object escape(Object node) {
        if (node instanceof Map<?, ?> m) {
            Map<Object, Object> out = new LinkedHashMap<>();
            m.forEach((k, v) -> out.put(k, escape(v)));
            return out;
        }
        if (node instanceof List<?> l) {
            return new ArrayList<>(l.stream().map(ComposeRules::escape).toList());
        }
        return node instanceof String s ? s.replace("$", "$$") : node;
    }

    // --- shape ------------------------------------------------------------

    static void checkTopLevel(Map<?, ?> root) {
        for (Object k : root.keySet()) {
            String key = String.valueOf(k);
            if (!TOP_KEYS.contains(key) && !key.startsWith("x-")) {
                throw new ComposeSpecException("top-level '" + key + ":' isn't supported on a deployed app");
            }
        }
        if (root.get("networks") instanceof Map<?, ?> nets) {
            nets.forEach((name, def) -> {
                // the platform writes its own traefik-public entry over whatever is there
                if (!"traefik-public".equals(name) && def instanceof Map<?, ?> d) {
                    d.forEach((k, v) -> {
                        boolean harmless = "internal".equals(k) || "driver".equals(k) && "bridge".equals(v)
                                || "external".equals(k) && Boolean.FALSE.equals(v);
                        if (!harmless) {
                            throw new ComposeSpecException("network '" + name + "': '" + k
                                    + ":' isn't allowed — an app has only its own private networks");
                        }
                    });
                }
            });
        }
    }

    static void checkService(String name, Map<?, ?> svc) {
        for (Object k : svc.keySet()) {
            String key = String.valueOf(k);
            if (!SERVICE_KEYS.contains(key) && !IGNORED_SERVICE_KEYS.contains(key) && !key.startsWith("x-")) {
                throw new ComposeSpecException("service '" + name + "': '" + key
                        + ":' isn't allowed on a deployed app — put it in compose.override.yaml (local only)");
            }
        }
        Object volumes = svc.get("volumes");
        if (volumes == null) {
            return;
        }
        if (!(volumes instanceof List<?> list)) {
            throw new ComposeSpecException("service '" + name + "': 'volumes:' must be a list");
        }
        for (Object entry : list) {
            if (entry instanceof Map<?, ?> m) {
                String type = String.valueOf(m.get("type"));
                boolean named = m.get("source") == null || PLAIN_NAME.matcher(String.valueOf(m.get("source"))).matches();
                if (!(type.equals("volume") && named || type.equals("tmpfs"))) {
                    throw new ComposeSpecException("service '" + name
                            + "': bind mounts and other mount types aren't allowed — use a named volume");
                }
            } else {
                String[] parts = String.valueOf(entry).split(":");
                if (parts.length > 1 && !PLAIN_NAME.matcher(parts[0]).matches()) {
                    throw new ComposeSpecException("service '" + name + "': bind mount '" + entry
                            + "' isn't allowed — use a named volume, or compose.override.yaml for local dev");
                }
            }
        }
    }

    static void checkWebName(String name) {
        if (!WEB_NAME.matcher(name).matches() || RESERVED_WEB_NAMES.contains(name)) {
            throw new ComposeSpecException("the web service can't be called '" + name
                    + "' — use a plain name such as 'web' or 'app'");
        }
    }

    /** A node is signed in to every team's registry on it, so a sidecar must not name another team's. */
    static void checkImageRegistry(String service, String image, String ownHost, String... platformDomains) {
        int slash = image.indexOf('/');
        String first = slash < 0 ? "" : image.substring(0, slash);
        if (!first.contains(".") && !first.contains(":")) {
            return; // Docker Hub
        }
        String host = first.toLowerCase(Locale.ROOT).replaceFirst(":\\d*$", "").replaceFirst("\\.+$", "");
        if (host.equalsIgnoreCase(ownHost)) {
            return;
        }
        for (String domain : platformDomains) {
            if (domain != null && !domain.isBlank()) {
                String d = domain.toLowerCase(Locale.ROOT);
                if (host.equals(d) || host.endsWith("." + d)) {
                    throw new ComposeSpecException("service '" + service + "': image '" + image
                            + "' is in another team's registry");
                }
            }
        }
    }

    /** Labels drive the proxy, the auto-updater and Compose itself; only the platform sets those. */
    static boolean platformLabel(String key) {
        String k = key.toLowerCase(Locale.ROOT);
        if (k.equals("ignition.web") || k.equals("ignition.health.path")) {
            return false;
        }
        return k.startsWith("traefik.") || k.startsWith("com.centurylinklabs.") || k.startsWith("com.docker.")
                || k.startsWith("ignition.");
    }
}
