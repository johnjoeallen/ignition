package net.dublinux.ignition.proxy;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;

import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import net.dublinux.ignition.config.IgnitionProperties;
import net.dublinux.ignition.traefik.TraefikDynamicConfig;

/**
 * Publishes any {@code host:port} at {@code <name>.proxy.<BASE_DOMAIN>} through the edge,
 * with no team behind it. The row is the truth; {@link TraefikDynamicConfig} writes (and on
 * startup rewrites) the Traefik file from it, so a lost work dir heals itself.
 */
@Service
public class ProxyRouteService {

    static final Pattern NAME = Pattern.compile("^[a-z0-9]([a-z0-9-]{0,38}[a-z0-9])?$");
    /** Characters safe to put in a Traefik file and a basic-auth pair. */
    static final Pattern USER = Pattern.compile("^[A-Za-z0-9._@-]{1,64}$");

    private final ProxyRouteRepository repo;
    private final TraefikDynamicConfig traefik;
    private final IgnitionProperties props;
    private final TargetGuard guard;
    private final BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder();

    public ProxyRouteService(ProxyRouteRepository repo, TraefikDynamicConfig traefik, IgnitionProperties props) {
        this.repo = repo;
        this.traefik = traefik;
        this.props = props;
        this.guard = new TargetGuard(props.getProxy().getDenyCidrs(), props.getProxy().getAllowCidrs());
    }

    public List<ProxyRoute> list() {
        return repo.findAll().stream().sorted(Comparator.comparing(ProxyRoute::name)).toList();
    }

    public String baseDomain() {
        return props.getBaseDomain();
    }

    public String publicHost(String name) {
        return name + ".proxy." + props.getBaseDomain();
    }

    /** What the console sends: the target as a URL ({@code https://10.0.0.5:8443}). */
    public record Request(String name, String target, boolean passHostHeader, boolean insecureTls,
                          ProxyRoute.Access access, String allowCidrs, String basicUser, String basicPassword,
                          String description) {}

    @Transactional
    public ProxyRoute create(Request in) {
        String name = in.name() == null ? "" : in.name().trim().toLowerCase(Locale.ROOT);
        if (!NAME.matcher(name).matches()) {
            throw new IllegalArgumentException(
                    "name must be 1–40 lowercase letters, digits or '-' (not at the start or end)");
        }
        if (repo.existsById(name)) {
            throw new IllegalArgumentException("a route named '" + name + "' already exists");
        }
        return save(new ProxyRoute(name, "http", "x", 1), in, true);
    }

    @Transactional
    public ProxyRoute update(String name, Request in) {
        ProxyRoute existing = repo.findById(name).orElseThrow(() -> new IllegalArgumentException("no such route"));
        return save(existing, in, false);
    }

    private ProxyRoute save(ProxyRoute base, Request in, boolean isNew) {
        Target t = parseTarget(in.target());
        guard.check(t.host());
        ProxyRoute r = isNew ? new ProxyRoute(base.name(), t.scheme(), t.host(), t.port()) : replace(base, t);
        r.setPassHostHeader(in.passHostHeader());
        r.setInsecureTls(in.insecureTls() && "https".equals(t.scheme()));
        r.setDescription(blankToNull(in.description()));
        ProxyRoute.Access access = in.access() == null ? ProxyRoute.Access.IP_ALLOWLIST : in.access();
        r.setAccess(access);
        switch (access) {
            case IP_ALLOWLIST -> {
                r.setAllowCidrs(cidrs(in.allowCidrs()));
                r.setBasic(null, null);
            }
            case BASIC -> {
                String user = in.basicUser() == null ? "" : in.basicUser().trim();
                if (!USER.matcher(user).matches()) {
                    throw new IllegalArgumentException("basic-auth user: letters, digits and . _ @ - only");
                }
                String hash = r.basicHash();
                if (in.basicPassword() != null && !in.basicPassword().isEmpty()) {
                    if (in.basicPassword().length() < 8) {
                        throw new IllegalArgumentException("basic-auth password must be at least 8 characters");
                    }
                    hash = bcrypt.encode(in.basicPassword());
                }
                if (hash == null) {
                    throw new IllegalArgumentException("set a basic-auth password");
                }
                r.setBasic(user, hash);
                r.setAllowCidrs(null);
            }
            case PUBLIC -> {
                r.setAllowCidrs(null);
                r.setBasic(null, null);
            }
        }
        ProxyRoute saved = repo.save(r);
        traefik.syncRoute(saved);
        return saved;
    }

    /** The target's identity can change on an edit; the row's key and creation time don't. */
    private ProxyRoute replace(ProxyRoute old, Target t) {
        ProxyRoute r = new ProxyRoute(old.name(), t.scheme(), t.host(), t.port());
        r.setBasic(old.basicUser(), old.basicHash());
        return r;
    }

    @Transactional
    public void delete(String name) {
        if (!repo.existsById(name)) {
            return;
        }
        repo.deleteById(name);
        traefik.removeRoute(name);
    }

    /** TCP reachability of every route's target from the controller, in parallel, ~1.5s at most. */
    public Map<String, Boolean> reachable(List<ProxyRoute> routes) {
        Map<String, CompletableFuture<Boolean>> f = new java.util.LinkedHashMap<>();
        for (ProxyRoute r : routes) {
            f.put(r.name(), CompletableFuture.supplyAsync(() -> {
                try (Socket s = new Socket()) {
                    s.connect(new InetSocketAddress(r.host(), r.port()), 1500);
                    return true;
                } catch (Exception e) {
                    return false;
                }
            }));
        }
        Map<String, Boolean> out = new java.util.LinkedHashMap<>();
        f.forEach((k, v) -> out.put(k, v.join()));
        return out;
    }

    // --- parsing -------------------------------------------------------------------------

    record Target(String scheme, String host, int port) {}

    static Target parseTarget(String raw) {
        String s = raw == null ? "" : raw.trim();
        String scheme = "http";
        if (s.startsWith("https://")) {
            scheme = "https";
            s = s.substring(8);
        } else if (s.startsWith("http://")) {
            s = s.substring(7);
        } else if (s.contains("://")) {
            throw new IllegalArgumentException("only http:// and https:// targets are supported");
        }
        if (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        if (s.contains("/") || s.contains("?") || s.contains("#") || s.contains("@") || s.contains(" ")) {
            throw new IllegalArgumentException("a target is just scheme://host:port — no path, user or query");
        }
        String host;
        String portText;
        if (s.startsWith("[")) {
            int end = s.indexOf(']');
            if (end < 0) {
                throw new IllegalArgumentException("unterminated [ in the target host");
            }
            host = s.substring(1, end);
            portText = s.length() > end + 1 && s.charAt(end + 1) == ':' ? s.substring(end + 2) : "";
        } else {
            int c = s.lastIndexOf(':');
            host = c < 0 ? s : s.substring(0, c);
            portText = c < 0 ? "" : s.substring(c + 1);
        }
        if (host.isBlank()) {
            throw new IllegalArgumentException("a target host is required");
        }
        int port;
        if (portText.isEmpty()) {
            port = "https".equals(scheme) ? 443 : 80;
        } else {
            try {
                port = Integer.parseInt(portText);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("'" + portText + "' is not a port number");
            }
        }
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("port must be 1–65535");
        }
        return new Target(scheme, host.toLowerCase(Locale.ROOT), port);
    }

    private static String cidrs(String raw) {
        List<String> out = new ArrayList<>();
        if (raw != null) {
            for (String c : raw.split("[,\\s]+")) {
                if (!c.isBlank()) {
                    out.add(TargetGuard.Cidr.parse(c.trim()).toString());
                }
            }
        }
        if (out.isEmpty()) {
            throw new IllegalArgumentException(
                    "an IP allow-list route needs at least one CIDR (e.g. 10.0.0.0/8) — or pick Public or Basic auth");
        }
        return String.join(",", out);
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
