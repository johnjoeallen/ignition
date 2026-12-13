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
import net.dublinux.ignition.docker.DockerCli;
import net.dublinux.ignition.traefik.TraefikDynamicConfig;

/**
 * Publishes any {@code host:port} at {@code <name>.proxy.<BASE_DOMAIN>} through the edge,
 * with no team behind it. The row is the truth; {@link TraefikDynamicConfig} writes (and on
 * startup rewrites) the Traefik file from it, so a lost work dir heals itself.
 */
@Service
public class ProxyRouteService {

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ProxyRouteService.class);

    static final Pattern NAME = Pattern.compile("^[a-z0-9]([a-z0-9-]{0,38}[a-z0-9])?$");
    /** Characters safe to put in a Traefik file and a basic-auth pair. */
    static final Pattern USER = Pattern.compile("^[A-Za-z0-9._@-]{1,64}$");

    private final ProxyRouteRepository repo;
    private final TraefikDynamicConfig traefik;
    private final IgnitionProperties props;
    private final TargetGuard guard;
    private final DockerCli docker;
    private final BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder();

    public ProxyRouteService(ProxyRouteRepository repo, TraefikDynamicConfig traefik, IgnitionProperties props,
                             DockerCli docker) {
        this.repo = repo;
        this.docker = docker;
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
        log.info("route {} {} -> {} (access {})", isNew ? "created" : "updated", publicHost(saved.name()),
                saved.targetUrl(), saved.access());
        event(saved.name(), (isNew ? "created" : "updated") + " -> " + saved.targetUrl() + ", access " + saved.access());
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
        lastDetail.remove(name);
        events.remove(name);
        log.info("route removed {}", publicHost(name));
    }

    /** What a check from the controller found, in words an operator can act on. */
    public record Check(boolean reachable, String detail) {}

    private final java.util.concurrent.ConcurrentHashMap<String, String> lastDetail = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Check every route's target from the controller, in parallel (a few seconds at most):
     * resolve the name, open a TCP connection, and if that works ask for {@code /} over HTTP(S).
     * The finding is logged whenever it <i>changes</i> for a route (not on every page load).
     */
    public Map<String, Check> check(List<ProxyRoute> routes) {
        Map<String, CompletableFuture<Check>> f = new java.util.LinkedHashMap<>();
        for (ProxyRoute r : routes) {
            f.put(r.name(), CompletableFuture.supplyAsync(() -> {
                Check c = probe(r);
                String was = lastDetail.put(r.name(), c.detail());
                if (!c.detail().equals(was)) {
                    event(r.name(), (c.reachable() ? "OK: " : "UNREACHABLE: ") + c.detail());
                    if (c.reachable()) {
                        log.info("route {} -> {}: {}", r.name(), r.targetUrl(), c.detail());
                    } else {
                        log.warn("route {} -> {}: {}", r.name(), r.targetUrl(), c.detail());
                    }
                }
                return c;
            }));
        }
        Map<String, Check> out = new java.util.LinkedHashMap<>();
        f.forEach((k, v) -> out.put(k, v.join()));
        return out;
    }

    private final java.util.concurrent.ConcurrentHashMap<String, java.util.ArrayDeque<String>> events =
            new java.util.concurrent.ConcurrentHashMap<>();

    private void event(String name, String msg) {
        var q = events.computeIfAbsent(name, k -> new java.util.ArrayDeque<>());
        synchronized (q) {
            q.addFirst(java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS) + "  " + msg);
            while (q.size() > 60) {
                q.removeLast();
            }
        }
    }

    /** What happened to a route since the control plane started, newest first. */
    public List<String> events(String name) {
        var q = events.get(name);
        if (q == null) {
            return List.of();
        }
        synchronized (q) {
            return new ArrayList<>(q);
        }
    }

    public java.util.Optional<ProxyRoute> find(String name) {
        return repo.findById(name);
    }

    /** Check every route once a minute, so a target going away or coming back shows in the log without anyone opening the page. */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelayString = "${ignition.proxy.check-interval-ms:60000}",
            initialDelayString = "${ignition.proxy.check-initial-delay-ms:30000}")
    public void backgroundCheck() {
        try {
            check(list());
        } catch (RuntimeException e) {
            log.warn("background route check failed", e);
        }
    }

    /**
     * What the edge Traefik logged for this route lately: access-log lines (status, duration) and
     * its proxy errors ({@code dial tcp …: i/o timeout}), found by the router name. Read from the
     * edge container on this host through the local Docker socket.
     */
    public List<String> edgeLog(String name) {
        var ps = docker.docker("local", List.of("ps", "--filter", "label=com.docker.compose.service=traefik",
                "--format", "{{.Names}}"));
        if (!ps.ok()) {
            return List.of("could not list containers on this host: " + ps.stderr().trim());
        }
        List<String> names = ps.stdout().lines().map(String::trim).filter(l -> !l.isEmpty()).toList();
        if (names.isEmpty()) {
            return List.of("no edge Traefik container found on this host (looked for the compose service 'traefik')");
        }
        List<String> out = new ArrayList<>();
        for (String c : names) {
            var lg = docker.docker("local", List.of("logs", "--tail", "5000", c));
            out.addAll(filterEdge(lg.stdout() + "\n" + lg.stderr(), name, 80));
        }
        if (out.isEmpty()) {
            out.add("nothing in the last 5000 lines of " + String.join(", ", names)
                    + " mentions route-" + name + " — the request may not be reaching the edge Traefik "
                    + "(check DNS and the nginx in front of it)");
        }
        return out;
    }

    /** The last {@code max} lines that mention this route's router. */
    static List<String> filterEdge(String logs, String name, int max) {
        String needle = "route-" + name + "@";
        List<String> hit = logs.lines().filter(l -> l.contains(needle)).toList();
        return new ArrayList<>(hit.subList(Math.max(0, hit.size() - max), hit.size()));
    }

    static Check probe(ProxyRoute r) {
        long t0 = System.nanoTime();
        java.net.InetAddress addr;
        try {
            addr = java.net.InetAddress.getByName(r.host());
        } catch (java.net.UnknownHostException e) {
            return new Check(false, "'" + r.host() + "' does not resolve from the controller");
        }
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress(addr, r.port()), 2000);
        } catch (java.net.SocketTimeoutException e) {
            return new Check(false, "no answer from " + addr.getHostAddress() + ":" + r.port()
                    + " in 2s — packets are being dropped (firewall, or no route from the controller)");
        } catch (java.net.ConnectException e) {
            String m = String.valueOf(e.getMessage());
            return new Check(false, m.contains("refused")
                    ? addr.getHostAddress() + ":" + r.port() + " refused the connection — nothing is listening there"
                    : "could not connect to " + addr.getHostAddress() + ":" + r.port() + " — " + m);
        } catch (java.io.IOException e) {
            return new Check(false, "could not connect to " + addr.getHostAddress() + ":" + r.port() + " — " + e.getMessage());
        }
        long tcpMs = (System.nanoTime() - t0) / 1_000_000;
        try {
            var builder = java.net.http.HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(3))
                    .followRedirects(java.net.http.HttpClient.Redirect.NEVER);
            if (r.insecureTls() && "https".equals(r.scheme())) {
                builder.sslContext(trustAll());
            }
            var req = java.net.http.HttpRequest.newBuilder(java.net.URI.create(r.targetUrl() + "/"))
                    .timeout(java.time.Duration.ofSeconds(4)).header("User-Agent", "ignition-route-check").GET().build();
            long t1 = System.nanoTime();
            var resp = builder.build().send(req, java.net.http.HttpResponse.BodyHandlers.discarding());
            return new Check(true, "connects (" + tcpMs + " ms); GET / answers HTTP " + resp.statusCode()
                    + " in " + (System.nanoTime() - t1) / 1_000_000 + " ms");
        } catch (java.net.http.HttpTimeoutException e) {
            return new Check(true, "connects (" + tcpMs + " ms) but GET / got no response in 4s — the app is slow or hung");
        } catch (javax.net.ssl.SSLException e) {
            return new Check(true, "connects (" + tcpMs + " ms) but the TLS handshake failed: " + e.getMessage()
                    + ("https".equals(r.scheme()) && !r.insecureTls()
                    ? " — if it uses an internal CA, tick 'skip target TLS check'" : ""));
        } catch (java.io.IOException e) {
            String m = String.valueOf(e.getMessage());
            return new Check(true, "connects (" + tcpMs + " ms) but GET / failed: "
                    + (m.contains("HTTP/1.1 header parser") || m.contains("received no bytes")
                    ? "the port answers but not as " + r.scheme().toUpperCase(Locale.ROOT)
                    + " (try the other scheme)" : m));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Check(true, "connects (" + tcpMs + " ms); HTTP check interrupted");
        } catch (RuntimeException e) {
            return new Check(true, "connects (" + tcpMs + " ms); HTTP check failed: " + e);
        }
    }

    private static javax.net.ssl.SSLContext trustAll() {
        try {
            var tm = new javax.net.ssl.X509ExtendedTrustManager() {
                public void checkClientTrusted(java.security.cert.X509Certificate[] c, String a, Socket s) { }
                public void checkServerTrusted(java.security.cert.X509Certificate[] c, String a, Socket s) { }
                public void checkClientTrusted(java.security.cert.X509Certificate[] c, String a, javax.net.ssl.SSLEngine e) { }
                public void checkServerTrusted(java.security.cert.X509Certificate[] c, String a, javax.net.ssl.SSLEngine e) { }
                public void checkClientTrusted(java.security.cert.X509Certificate[] c, String a) { }
                public void checkServerTrusted(java.security.cert.X509Certificate[] c, String a) { }
                public java.security.cert.X509Certificate[] getAcceptedIssuers() { return new java.security.cert.X509Certificate[0]; }
            };
            var ctx = javax.net.ssl.SSLContext.getInstance("TLS");
            ctx.init(null, new javax.net.ssl.TrustManager[] {tm}, null);
            return ctx;
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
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
