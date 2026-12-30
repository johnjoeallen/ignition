package net.dublinux.ignition.forgejo;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import net.dublinux.ignition.config.IgnitionProperties;
import net.dublinux.ignition.node.NodeRepository;
import net.dublinux.ignition.zone.ZoneRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Per-zone Forgejo REST wrapper. Uses the bot service account's token minted at
 * provisioning (the encrypted {@code forgejo_token} / {@code forgejo_url}
 * {@code zone_secret} rows) — the zone admin never sees it.
 */
@Component
public class ForgejoClient {

    private static final Logger log = LoggerFactory.getLogger(ForgejoClient.class);

    /** {@code (status, body)} — body is a parsed JSON node, or an {@code {"error": …}} node. */
    public record Response(int status, JsonNode body) {
        public boolean ok() {
            return status >= 200 && status < 300;
        }

        public String message() {
            if (body != null && body.hasNonNull("message")) {
                return body.get("message").asText();
            }
            if (body != null && body.hasNonNull("error")) {
                return body.get("error").asText();
            }
            return body == null ? "" : body.toString();
        }
    }

    private final ZoneRepository zones;
    private final NodeRepository nodes;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http;

    public ForgejoClient(IgnitionProperties props, ZoneRepository zones, NodeRepository nodes) {
        this.zones = zones;
        this.nodes = nodes;
        this.http = buildClient(props.isInsecureTls());
    }

    /** A GET with no credentials — what an anonymous visitor would get. */
    public Response getAnonymous(String slug, String path) {
        return send(slug, "GET", path, null, null, "anonymous");
    }

    public Response get(String slug, String path) {
        return send(slug, "GET", path, null);
    }

    public Response post(String slug, String path, Map<String, ?> body) {
        return send(slug, "POST", path, body);
    }

    /** A POST that may take a long time, such as importing a repository. */
    public Response postSlow(String slug, String path, Map<String, ?> body) {
        slow.set(true);
        try {
            return send(slug, "POST", path, body);
        } finally {
            slow.remove();
        }
    }

    private final ThreadLocal<Boolean> slow = new ThreadLocal<>();

    public Response put(String slug, String path, Map<String, ?> body) {
        return send(slug, "PUT", path, body);
    }

    public Response patch(String slug, String path, Map<String, ?> body) {
        return send(slug, "PATCH", path, body);
    }

    public Response delete(String slug, String path) {
        return send(slug, "DELETE", path, null);
    }

    /**
     * Same as {@link #post}, but authenticated as HTTP Basic (the bot's own
     * username:password) instead of its usual bearer token. Forgejo/Gitea
     * deliberately refuses token auth on the personal-access-token endpoints
     * — create and delete both — since a leaked token minting or revoking
     * more tokens would defeat the point of being able to revoke it. So a
     * {@code sudo=<username>} call to mint or delete *someone else's* token
     * has to go in as Basic even though every other admin call here uses the
     * token. Confirmed against a live instance: token auth on these two gets
     * a flat {@code 401 auth method not allowed}.
     */
    public Response postBasicAuth(String slug, String path, Map<String, ?> body) {
        return sendBasicAuth(slug, "POST", path, body);
    }

    public Response getBasicAuth(String slug, String path) {
        return sendBasicAuth(slug, "GET", path, null);
    }

    public Response deleteBasicAuth(String slug, String path) {
        return sendBasicAuth(slug, "DELETE", path, null);
    }

    /**
     * Same as {@link #get}/{@link #post}, but authenticated as the calling
     * Ignition user's own personal access token (see {@code UserSecretCipher},
     * {@code ZoneService.GitCreds}) instead of the bot's — so an issue,
     * branch, PR or merge is attributed to the actual person, not
     * {@code ignition-bot}. {@code userToken} is a plain value the caller
     * already decrypted; never logged.
     */
    public Response getAsUser(String slug, String path, String userToken) {
        return sendAsUser(slug, "GET", path, null, userToken);
    }

    public Response postAsUser(String slug, String path, Map<String, ?> body, String userToken) {
        return sendAsUser(slug, "POST", path, body, userToken);
    }

    public Response patchAsUser(String slug, String path, Map<String, ?> body, String userToken) {
        return sendAsUser(slug, "PATCH", path, body, userToken);
    }

    public Response deleteAsUser(String slug, String path, String userToken) {
        return sendAsUser(slug, "DELETE", path, null, userToken);
    }

    private Response sendAsUser(String slug, String method, String path, Map<String, ?> body, String userToken) {
        if (userToken == null || userToken.isBlank()) {
            return new Response(401, error("you have no personal access token on file for this team yet"));
        }
        return send(slug, method, path, body, "token " + userToken, "token …" + tail(userToken));
    }

    private Response send(String slug, String method, String path, Map<String, ?> body) {
        String token = zones.secret(slug, "forgejo_token");
        if (token.isBlank()) {
            log.warn("[{}] {} {} — no forgejo_token secret yet (zone not fully provisioned?)", slug, method, path);
            return new Response(503, error("zone has no Forgejo admin token yet"));
        }
        return send(slug, method, path, body, "token " + token, "token …" + tail(token));
    }

    private Response sendBasicAuth(String slug, String method, String path, Map<String, ?> body) {
        String user = zones.secret(slug, "forgejo_username");
        String pass = zones.secret(slug, "forgejo_password");
        if (user.isBlank() || pass.isBlank()) {
            log.warn("[{}] {}(basic) {} — no forgejo_username/forgejo_password secret yet", slug, method, path);
            return new Response(503, error("zone has no Forgejo admin credentials yet"));
        }
        String basic = Base64.getEncoder().encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
        return send(slug, method + "(basic)", path, body, "Basic " + basic, "as " + user);
    }

    /**
     * @param authDescription logged in place of the credential itself — either
     *                        {@code "token …<last 4>"} or {@code "as <bot username>"}.
     */
    private Response send(String slug, String method, String path, Map<String, ?> body,
                          String authorizationHeader, String authDescription) {
        // Reach the zone's Forgejo directly, never through the public edge (the public
        // git.<slug>.<domain> name isn't resolvable from in here, and this avoids a hairpin):
        //  - zone on this host: over the shared docker network, by container_name
        //    (zone-compose.yml.tmpl);
        //  - zone on a node behind the edge: at that node's internal Traefik
        //    (http://<edge address>:80) with the zone's git Host header — the node's Traefik
        //    routes it to the container, and the container name means nothing from here.
        EdgeTarget edge = edgeTarget(slug);
        String url = base(slug, edge) + "/api/v1" + path;
        log.info("[{}] -> {} {} ({}, body keys {})", slug, method, url,
                authDescription, body == null ? "none" : body.keySet());
        try {
            HttpRequest.BodyPublisher pub = body == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body));
            HttpRequest.Builder rb = HttpRequest.newBuilder(URI.create(url))
                    .timeout(slow.get() != null ? Duration.ofMinutes(30) : Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .method(method.replace("(basic)", ""), pub);
            if (authorizationHeader != null) {
                rb.header("Authorization", authorizationHeader);
            }
            if (edge != null) {
                rb.header("Host", edge.gitHost());
            }
            HttpRequest req = rb.build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
            String raw = res.body();
            JsonNode node = (raw == null || raw.isBlank()) ? json.nullNode() : safeParse(raw);
            Response out = new Response(res.statusCode(), node);
            if (out.ok()) {
                log.info("[{}] <- {} {} {}", slug, method, path, res.statusCode());
            } else {
                // Forgejo's own error body — never anything we sent, safe to log in full.
                log.warn("[{}] <- {} {} {} : {}", slug, method, path, res.statusCode(),
                        raw == null ? "" : (raw.length() > 1000 ? raw.substring(0, 1000) + "…" : raw));
            }
            return out;
        } catch (java.io.IOException e) {
            log.warn("[{}] {} {} failed: {}: {}", slug, method, path,
                    e.getClass().getSimpleName(), e.getMessage());
            return new Response(502, error(e.getMessage()));
        } catch (JacksonException e) {
            log.warn("[{}] {} {} — response wasn't valid JSON: {}", slug, method, path, e.getMessage());
            return new Response(502, error(e.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Response(502, error("interrupted"));
        }
    }

    private static String base(String slug, EdgeTarget edge) {
        // (an edge address is a bare host in production, so :80; a host:port is accepted for tests)
        return edge != null
                ? "http://" + (edge.address().contains(":") ? edge.address() : edge.address() + ":80")
                : "http://zone-" + slug + "-forgejo:3000";
    }

    // --- the web UI, for what the API does not offer -----------------------

    /** The end of a downloaded log; {@code first} is its first line and {@code total} the whole file's lines. */
    public record Log(String first, java.util.List<String> lines, int total) {}

    public interface WebSession {
        /** The last {@code max} lines of a job's log, or null if there is none at that address. */
        Log log(String path, int max);
    }

    private static final java.util.regex.Pattern CSRF =
            java.util.regex.Pattern.compile("name=\"_csrf\" value=\"([^\"]*)\"");
    private static final int MAX_LINE = 500;

    /** Signs in to the zone's web UI as the bot; empty if it can't. The cookies never leave this class. */
    public java.util.Optional<WebSession> webSignIn(String slug) {
        String user = zones.secret(slug, "forgejo_username");
        String pass = zones.secret(slug, "forgejo_password");
        if (user.isBlank() || pass.isBlank()) {
            return java.util.Optional.empty();
        }
        EdgeTarget edge = edgeTarget(slug);
        String base = base(slug, edge);
        var cookies = new java.util.LinkedHashMap<String, String>();
        try {
            var page = http.send(web(base + "/user/login", edge, cookies).build(), HttpResponse.BodyHandlers.ofString());
            keep(page, cookies);
            String form = "user_name=" + encode(user) + "&password=" + encode(pass);
            var csrf = CSRF.matcher(page.body()); // Forgejo 11 asks for it, 15 has none
            if (csrf.find()) {
                form += "&_csrf=" + encode(csrf.group(1));
            }
            var signedIn = http.send(web(base + "/user/login", edge, cookies)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.discarding());
            if (signedIn.statusCode() != 303) { // a refused password answers 200 with the form again
                log.warn("[{}] web sign-in refused ({})", slug, signedIn.statusCode());
                return java.util.Optional.empty();
            }
            keep(signedIn, cookies);
        } catch (java.io.IOException e) {
            log.warn("[{}] web sign-in failed: {}", slug, e.getMessage());
            return java.util.Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return java.util.Optional.empty();
        }
        return java.util.Optional.of((path, max) -> download(slug, web(base + path, edge, cookies).build(), max));
    }

    private Log download(String slug, HttpRequest request, int max) {
        try {
            var res = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            try (var in = new java.io.BufferedReader(new java.io.InputStreamReader(res.body(), StandardCharsets.UTF_8))) {
                if (res.statusCode() != 200) {
                    return null;
                }
                var last = new java.util.ArrayDeque<String>();
                String first = null;
                int total = 0;
                for (String line = in.readLine(); line != null; line = in.readLine()) {
                    if (line.length() > MAX_LINE) {
                        line = line.substring(0, MAX_LINE) + "…";
                    }
                    if (first == null) {
                        first = line;
                    }
                    last.add(line);
                    total++;
                    if (last.size() > max) {
                        last.remove();
                    }
                }
                return new Log(first == null ? "" : first, java.util.List.copyOf(last), total);
            }
        } catch (java.io.IOException e) {
            log.warn("[{}] reading a log failed: {}", slug, e.getMessage());
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private static HttpRequest.Builder web(String url, EdgeTarget edge, Map<String, String> cookies) {
        var rb = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30));
        if (edge != null) {
            rb.header("Host", edge.gitHost());
        }
        if (!cookies.isEmpty()) {
            rb.header("Cookie", cookies.entrySet().stream().map(c -> c.getKey() + "=" + c.getValue())
                    .collect(java.util.stream.Collectors.joining("; ")));
        }
        return rb;
    }

    private static void keep(HttpResponse<?> res, Map<String, String> cookies) {
        for (String set : res.headers().allValues("Set-Cookie")) {
            String[] pair = set.split(";", 2)[0].split("=", 2);
            if (pair.length == 2 && !pair[1].isEmpty()) {
                cookies.put(pair[0], pair[1]);
            }
        }
    }

    private static String encode(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String tail(String token) {
        return token.length() <= 4 ? "…" : token.substring(token.length() - 4);
    }

    private JsonNode safeParse(String raw) {
        try {
            return json.readTree(raw);
        } catch (JacksonException e) {
            return error(raw.length() > 400 ? raw.substring(0, 400) : raw);
        }
    }

    private JsonNode error(String msg) {
        return json.createObjectNode().put("error", msg);
    }

    /** Where a zone behind the edge's Forgejo is reached: its node's internal Traefik, with this Host. */
    private record EdgeTarget(String address, String gitHost) {}

    private EdgeTarget edgeTarget(String slug) {
        return zones.find(slug)
                .flatMap(z -> nodes.findById(z.node())
                        .filter(net.dublinux.ignition.node.Node::internalOnly)
                        .map(n -> new EdgeTarget(n.edgeAddress(), z.gitHost())))
                .orElse(null);
    }

    public static HttpClient buildClient(boolean insecure) {
        HttpClient.Builder b = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10));
        if (insecure) {
            try {
                SSLContext ctx = SSLContext.getInstance("TLS");
                ctx.init(null, new TrustManager[]{new X509TrustManager() {
                    public void checkClientTrusted(java.security.cert.X509Certificate[] c, String a) {}
                    public void checkServerTrusted(java.security.cert.X509Certificate[] c, String a) {}
                    public java.security.cert.X509Certificate[] getAcceptedIssuers() {
                        return new java.security.cert.X509Certificate[0];
                    }
                }}, new java.security.SecureRandom());
                b.sslContext(ctx);
            } catch (Exception e) {
                throw new IllegalStateException("insecure TLS context", e);
            }
        }
        return b.build();
    }
}
