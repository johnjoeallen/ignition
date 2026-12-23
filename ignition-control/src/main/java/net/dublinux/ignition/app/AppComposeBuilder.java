package net.dublinux.ignition.app;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.dublinux.ignition.config.IgnitionProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;

/**
 * Turns an app repo's own {@code compose.yaml} into the compose file the control
 * plane runs on the zone's node — or, when the repo has none, synthesises the
 * single-service file that {@code app-compose.tmpl} used to render.
 *
 * <p>The transform is the security boundary (see the CLAUDE.md "concentrated
 * blast radius" note): a small set of keys is rejected outright, a few local-dev
 * conveniences are stripped, and every service is pinned to a resource limit and
 * to the project's private network — only the one {@code ignition.web=true}
 * service is put on {@code traefik-public} and given a router.
 *
 * <p>Built in code, not templated — same reasoning as {@code runner-config.yml}
 * (variable structure). YAML is parsed with a {@link SafeConstructor} (no
 * arbitrary type instantiation) and re-dumped block-style.
 */
@Component
public class AppComposeBuilder {

    private static final Logger log = LoggerFactory.getLogger(AppComposeBuilder.class);

    public static final List<String> COMPOSE_FILENAMES =
            List.of("compose.yaml", "compose.yml", "docker-compose.yaml", "docker-compose.yml");

    /** Service keys that are never allowed — a hard deploy failure. */
    private static final List<String> REJECTED_SERVICE_KEYS = List.of(
            "privileged", "cap_add", "devices", "network_mode", "pid", "ipc",
            "userns_mode", "security_opt", "sysctls", "extends", "volumes_from");

    /** The label that marks the one routed service. */
    static final String WEB_LABEL = "ignition.web";

    private static final String TRAEFIK_NET = "traefik-public";

    private final IgnitionProperties props;

    private net.dublinux.ignition.zone.QuotaService quotas;

    public AppComposeBuilder(IgnitionProperties props) {
        this.props = props;
    }

    /** Per-zone limits; unset (e.g. in unit tests) means the platform defaults from {@code props}. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setQuotas(net.dublinux.ignition.zone.QuotaService quotas) {
        this.quotas = quotas;
    }

    private net.dublinux.ignition.zone.ZoneLimits limitsFor(String slug) {
        if (quotas != null) {
            return quotas.limits(slug);
        }
        var q = props.getQuotas();
        return new net.dublinux.ignition.zone.ZoneLimits(q.getCpuForgejo(), q.getMemForgejo(), q.getCpuDind(), q.getMemDind(),
                q.getCpuRunner(), q.getMemRunner(), q.getCpuApp(), q.getMemApp(), q.getCpuSvc(), q.getMemSvc());
    }

    /**
     * @param composeYaml the repo's compose file contents, or {@code null}/blank
     *                    for the synthesised single-service case
     * @param envFile     the repo's {@code .env} contents at the deployed ref,
     *                    or {@code null} — {@code KEY=VALUE} lines merged into
     *                    the web service's {@code environment:} ({@code PORT}
     *                    stays platform-controlled)
     * @param image       the web service's image (from {@code /deploy}) — always wins
     * @param port        the web container port to route to when the compose
     *                    doesn't declare one
     */
    public String build(String slug, String name, Channel channel,
                        String image, int port, String composeYaml, String envFile) {
        return build(slug, name, channel, image, port, composeYaml, envFile, Map.of());
    }

    /**
     * As above, plus the app's console-managed {@code secrets}: merged into the
     * web service's environment after {@code .env}, so they win ({@code PORT}
     * still stays platform-controlled).
     */
    public String build(String slug, String name, Channel channel,
                        String image, int port, String composeYaml, String envFile,
                        Map<String, String> secrets) {
        return build(slug, name, channel, image, port, composeYaml, envFile, secrets, false);
    }

    /**
     * As above. {@code internalOnly} is for a node that sits behind the controller's edge:
     * the router goes on the node Traefik's plain-HTTP {@code web} entrypoint with no TLS
     * (the edge terminates TLS and proxies here over the private link).
     */
    public String build(String slug, String name, Channel channel,
                        String image, int port, String composeYaml, String envFile,
                        Map<String, String> secrets, boolean internalOnly) {
        return build(slug, name, channel, image, port, composeYaml, envFile, secrets, internalOnly,
                "app-" + slug + "-" + name + channel.projectSuffix());
    }

    /** As above, under an explicit compose project — a renamed app keeps the project its volumes belong to. */
    public String build(String slug, String name, Channel channel,
                        String image, int port, String composeYaml, String envFile,
                        Map<String, String> secrets, boolean internalOnly, String project) {
        return build(slug, name, channel, image, port, composeYaml, envFile, secrets, internalOnly, project, false);
    }

    /**
     * As above. With a LAN domain configured every app also answers on
     * {@code <name>.<apps|dev>.<slug>.<lan domain>}; {@code lanOnly} drops the public host entirely,
     * so the app has no public router at all (LAN-ACCESS-DESIGN.md).
     */
    public String build(String slug, String name, Channel channel,
                        String image, int port, String composeYaml, String envFile,
                        Map<String, String> secrets, boolean internalOnly, String project, boolean lanOnly) {
        return build(slug, name, channel, image, port, composeYaml, envFile, secrets, internalOnly, project,
                lanOnly, false);
    }

    /** As above; {@code publicOnly} drops the LAN host instead. */
    public String build(String slug, String name, Channel channel,
                        String image, int port, String composeYaml, String envFile,
                        Map<String, String> secrets, boolean internalOnly, String project, boolean lanOnly,
                        boolean publicOnly) {
        var lan = props.getLan();
        if (lanOnly && !lan.enabled()) {
            throw new ComposeSpecException("this app is set to LAN only, but no LAN domain is configured (ignition.lan.domain)");
        }
        Map<String, String> env = parseEnv(envFile);
        env.putAll(secrets);
        Map<String, Object> root = (composeYaml == null || composeYaml.isBlank())
                ? synthesised()
                : parse(composeYaml);

        Map<String, Object> services = asMap(root.get("services"));
        if (services == null || services.isEmpty()) {
            throw new ComposeSpecException("compose.yaml declares no services");
        }
        rejectTopLevel(root);

        String webName = findWebService(services);
        String host = "%s.%s.%s.%s".formatted(name, channel.subdomain(), slug, props.getBaseDomain());
        String lanHost = lan.enabled() && !publicOnly
                ? "%s.%s.%s.%s".formatted(name, channel.subdomain(), slug, lan.getDomain()) : null;

        int webPort = port;
        for (var e : services.entrySet()) {
            String svcName = e.getKey();
            Map<String, Object> svc = asMap(e.getValue());
            if (svc == null) {
                throw new ComposeSpecException("service '" + svcName + "' has no definition");
            }
            boolean isWeb = svcName.equals(webName);
            rejectDisallowed(svcName, svc);
            handleBuild(svcName, svc, isWeb);
            Integer declared = stripPortsReturningContainerPort(svc);
            svc.remove("container_name");
            if (svc.remove("env_file") != null) {
                // Ignition injects the repo's .env itself (at the deploy ref) —
                // an env_file: entry would point at a path we don't fetch, so
                // drop it rather than fail. Non-.env vars: use compose.override.yaml.
                log.info("compose transform: dropped env_file from '{}' (Ignition merges .env directly)", svcName);
            }
            svc.put("restart", "unless-stopped");
            collectAndValidateVolumes(svcName, svc);

            if (isWeb) {
                if (declared != null) {
                    webPort = declared;
                }
                svc.put("image", image);
                putWebNetworks(svc);
                putWebLabels(svc, project, host, internalOnly, lanHost, lanOnly, channel.subdomain(), slug);
                Map<String, Object> l = labelsAsMap(svc);
                l.put("ignition.zone", slug);
                l.put("ignition.app", name);
                svc.put("labels", l);
                mergeEnvFile(svc, env);
                ensurePortEnv(svc, webPort);
                limit(svc, limitsFor(slug).cpuApp(), limitsFor(slug).memApp());
            } else {
                requireCleanImage(svcName, svc);
                pinToDefaultNetwork(svc);
                stripTraefikLabels(svc);
                limit(svc, limitsFor(slug).cpuSvc(), limitsFor(slug).memSvc());
            }
        }

        root.put("name", project);
        root.put("services", services);
        putTopLevelNetworks(root);
        declareNamedVolumes(root, services);
        root.remove("version");

        return "# generated by ignition-control from the app's compose.yaml — do not edit\n"
                + dump(root);
    }

    /**
     * The same stack, routed for another node: only the platform's own router labels are written again (they
     * depend on whether the node sits behind the controller's edge). Everything else in {@code rendered} — images,
     * environment, services, volumes — is left as it was deployed.
     */
    public String relabel(String rendered, String slug, String name, Channel channel, boolean internalOnly,
                          String project, boolean lanOnly, boolean publicOnly) {
        var lan = props.getLan();
        if (lanOnly && !lan.enabled()) {
            throw new ComposeSpecException("this app is set to LAN only, but no LAN domain is configured (ignition.lan.domain)");
        }
        Map<String, Object> root = parse(rendered);
        String portLabel = "traefik.http.services." + project + ".loadbalancer.server.port";
        Map<String, Object> web = null;
        for (Object o : asMap(root.get("services")).values()) {
            Map<String, Object> svc = asMap(o);
            if (svc != null && svc.containsKey("labels") && labelsAsMap(svc).containsKey(portLabel)) {
                web = svc;
            }
        }
        if (web == null) {
            throw new ComposeSpecException("the rendered compose file has no web service for " + project);
        }
        Map<String, Object> labels = labelsAsMap(web);
        Object port = labels.get(portLabel);
        String r = "traefik.http.routers." + project;
        labels.keySet().removeIf(k -> k.startsWith(r + ".") || k.startsWith(r + LAN_ROUTER_SUFFIX + "."));
        web.put("labels", labels);
        String host = "%s.%s.%s.%s".formatted(name, channel.subdomain(), slug, props.getBaseDomain());
        String lanHost = lan.enabled() && !publicOnly
                ? "%s.%s.%s.%s".formatted(name, channel.subdomain(), slug, lan.getDomain()) : null;
        putWebLabels(web, project, host, internalOnly, lanHost, lanOnly, channel.subdomain(), slug);
        labels = labelsAsMap(web);
        labels.put(portLabel, port);
        web.put("labels", labels);
        return "# generated by ignition-control from the app's compose.yaml — do not edit\n" + dump(root);
    }

    /**
     * A deployed stack, rewritten to run for another team: its project, the platform's router labels, the web
     * image and the team's resource limits change. Services, environment and volumes are left as deployed.
     */
    public String retarget(String rendered, String oldProject, String newProject, String newSlug, String name,
                           Channel channel, String image, boolean internalOnly, boolean lanOnly, boolean publicOnly) {
        var lan = props.getLan();
        if (lanOnly && !lan.enabled()) {
            throw new ComposeSpecException("this app is set to LAN only, but no LAN domain is configured (ignition.lan.domain)");
        }
        Map<String, Object> root = parse(rendered);
        String portLabel = "traefik.http.services." + oldProject + ".loadbalancer.server.port";
        Map<String, Object> services = asMap(root.get("services"));
        boolean found = false;
        for (Object o : services.values()) {
            Map<String, Object> svc = asMap(o);
            boolean web = svc.containsKey("labels") && labelsAsMap(svc).containsKey(portLabel);
            if (!web) {
                limit(svc, limitsFor(newSlug).cpuSvc(), limitsFor(newSlug).memSvc());
                continue;
            }
            found = true;
            Map<String, Object> labels = labelsAsMap(svc);
            Object port = labels.get(portLabel);
            labels.keySet().removeIf(k -> k.startsWith("traefik.http.routers." + oldProject + ".")
                    || k.startsWith("traefik.http.routers." + oldProject + LAN_ROUTER_SUFFIX + ".")
                    || k.startsWith("traefik.http.services." + oldProject + ".")
                    || k.startsWith("traefik.http.middlewares." + oldProject + "-fresh."));
            labels.put("ignition.zone", newSlug);
            svc.put("labels", labels);
            svc.put("image", image);
            String host = "%s.%s.%s.%s".formatted(name, channel.subdomain(), newSlug, props.getBaseDomain());
            String lanHost = lan.enabled() && !publicOnly
                    ? "%s.%s.%s.%s".formatted(name, channel.subdomain(), newSlug, lan.getDomain()) : null;
            putWebLabels(svc, newProject, host, internalOnly, lanHost, lanOnly, channel.subdomain(), newSlug);
            labels = labelsAsMap(svc);
            labels.put("traefik.http.services." + newProject + ".loadbalancer.server.port", port);
            svc.put("labels", labels);
            limit(svc, limitsFor(newSlug).cpuApp(), limitsFor(newSlug).memApp());
        }
        if (!found) {
            throw new ComposeSpecException("the rendered compose file has no web service for " + oldProject);
        }
        root.put("name", newProject);
        return "# generated by ignition-control from the app's compose.yaml — do not edit\n" + dump(root);
    }

    // --- the no-file case: what app-compose.tmpl used to render ----------------

    private Map<String, Object> synthesised() {
        Map<String, Object> web = new LinkedHashMap<>();
        web.put("labels", new LinkedHashMap<>(Map.of(WEB_LABEL, "true")));
        Map<String, Object> services = new LinkedHashMap<>();
        services.put("web", web);
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("services", services);
        return root;
    }

    // --- parse ---------------------------------------------------------------

    private Map<String, Object> parse(String yaml) {
        LoaderOptions opts = new LoaderOptions();
        opts.setMaxAliasesForCollections(50);
        opts.setCodePointLimit(512 * 1024);
        try {
            Object o = new Yaml(new SafeConstructor(opts)).load(yaml);
            if (!(o instanceof Map)) {
                throw new ComposeSpecException("compose.yaml must be a YAML mapping");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> m = (Map<String, Object>) o;
            return m;
        } catch (YAMLException e) {
            throw new ComposeSpecException("compose.yaml isn't valid YAML: " + e.getMessage());
        }
    }

    // --- rejects -----------------------------------------------------------

    private void rejectTopLevel(Map<String, Object> root) {
        for (String k : List.of("configs", "secrets")) {
            if (root.containsKey(k)) {
                throw new ComposeSpecException("top-level '" + k + ":' isn't supported — "
                        + "inline the values or move them to compose.override.yaml");
            }
        }
    }

    private void rejectDisallowed(String svcName, Map<String, Object> svc) {
        for (String k : REJECTED_SERVICE_KEYS) {
            if (svc.containsKey(k)) {
                throw new ComposeSpecException("service '" + svcName + "': '" + k
                        + ":' isn't allowed on a deployed app — put it in compose.override.yaml (local only)");
            }
        }
    }

    private void handleBuild(String svcName, Map<String, Object> svc, boolean isWeb) {
        if (!svc.containsKey("build")) {
            return;
        }
        if (isWeb) {
            svc.remove("build"); // the image comes from /deploy
        } else {
            throw new ComposeSpecException("service '" + svcName + "': the platform can't build it — "
                    + "use a prebuilt 'image:' (any registry; a small blocklist applies)");
        }
    }

    private void requireCleanImage(String svcName, Map<String, Object> svc) {
        Object img = svc.get("image");
        if (!(img instanceof String s) || s.isBlank()) {
            throw new ComposeSpecException("service '" + svcName + "' needs an 'image:'");
        }
        String repo = s.replaceFirst("@sha256:.*$", "").replaceFirst(":[^/:]+$", "");
        for (String pattern : props.getServices().getBlockedImages()) {
            if (globMatch(pattern.trim(), s) || globMatch(pattern.trim(), repo)) {
                throw new ComposeSpecException("service '" + svcName + "': image '" + s
                        + "' is blocked by platform policy");
            }
        }
    }

    // --- volumes ----------------------------------------------------------

    private void collectAndValidateVolumes(String svcName, Map<String, Object> svc) {
        Object v = svc.get("volumes");
        if (v == null) {
            return;
        }
        if (!(v instanceof List<?> list)) {
            throw new ComposeSpecException("service '" + svcName + "': 'volumes:' must be a list");
        }
        for (Object entry : list) {
            if (entry instanceof String s) {
                String source = s.contains(":") ? s.substring(0, s.indexOf(':')) : "";
                if (isHostPath(source)) {
                    throw new ComposeSpecException("service '" + svcName + "': bind mount '" + s
                            + "' isn't allowed — use a named volume, or compose.override.yaml for local dev");
                }
            } else if (entry instanceof Map<?, ?> m) {
                if ("bind".equals(String.valueOf(m.get("type")))) {
                    throw new ComposeSpecException("service '" + svcName
                            + "': bind mounts aren't allowed — use a named volume");
                }
            }
        }
    }

    private static boolean isHostPath(String source) {
        return source.startsWith("/") || source.startsWith("./") || source.startsWith("../")
                || source.startsWith("~") || source.startsWith("$") || source.startsWith(".\\")
                || source.matches("^[A-Za-z]:[\\\\/].*");
    }

    private void declareNamedVolumes(Map<String, Object> root, Map<String, Object> services) {
        Map<String, Object> declared = asMap(root.get("volumes"));
        if (declared == null) {
            declared = new LinkedHashMap<>();
        }
        for (Object svcObj : services.values()) {
            Map<String, Object> svc = asMap(svcObj);
            if (svc == null || !(svc.get("volumes") instanceof List<?> list)) {
                continue;
            }
            for (Object entry : list) {
                if (entry instanceof String s && s.contains(":")) {
                    String source = s.substring(0, s.indexOf(':'));
                    if (!isHostPath(source) && !source.isEmpty() && !declared.containsKey(source)) {
                        declared.put(source, null);
                    }
                }
            }
        }
        // A volume belongs to the app's own project, on the default driver: `external:` or `name:` would reach
        // another team's data, driver options can mount a host path, and none of them could be moved safely.
        for (var e : declared.entrySet()) {
            Map<String, Object> def = asMap(e.getValue());
            if (def == null) {
                continue;
            }
            for (String k : List.of("external", "name", "driver", "driver_opts")) {
                Object v = def.get(k);
                boolean harmless = k.equals("external") && Boolean.FALSE.equals(v) || k.equals("driver") && "local".equals(v);
                if (def.containsKey(k) && !harmless) {
                    throw new ComposeSpecException("volume '" + e.getKey() + "': '" + k
                            + ":' isn't allowed on a deployed app — declare a plain named volume");
                }
            }
        }
        if (!declared.isEmpty()) {
            root.put("volumes", declared);
        }
    }

    // --- ports ----------------------------------------------------------

    /** Removes host {@code ports:} bindings; returns the container port to route to, if it can tell. */
    private Integer stripPortsReturningContainerPort(Map<String, Object> svc) {
        Integer found = null;
        Object ports = svc.remove("ports");
        if (ports instanceof List<?> list) {
            for (Object p : list) {
                Integer cp = containerPortOf(p);
                if (cp != null) {
                    found = cp;
                    break;
                }
            }
        }
        if (found == null && svc.get("expose") instanceof List<?> exp && !exp.isEmpty()) {
            found = intOrNull(exp.get(0));
        }
        return found;
    }

    private Integer containerPortOf(Object p) {
        if (p instanceof Integer i) {
            return i;
        }
        if (p instanceof Map<?, ?> m) {
            return intOrNull(m.get("target"));
        }
        if (p instanceof String s) {
            // "8080", "8080:80", "127.0.0.1:8080:80", "80/tcp"
            String spec = s.split("/")[0];
            String[] parts = spec.split(":");
            return intOrNull(parts[parts.length - 1]);
        }
        return null;
    }

    // --- networks -------------------------------------------------------

    private void putWebNetworks(Map<String, Object> svc) {
        Object nets = svc.get("networks");
        if (nets instanceof Map<?, ?> m) {
            @SuppressWarnings("unchecked")
            Map<String, Object> mm = (Map<String, Object>) m;
            mm.putIfAbsent("default", null);
            mm.putIfAbsent(TRAEFIK_NET, null);
        } else {
            List<String> list = nets instanceof List<?> l
                    ? new ArrayList<>(l.stream().map(String::valueOf).toList())
                    : new ArrayList<>();
            if (!list.contains("default")) {
                list.add("default");
            }
            if (!list.contains(TRAEFIK_NET)) {
                list.add(TRAEFIK_NET);
            }
            svc.put("networks", list);
        }
    }

    private void pinToDefaultNetwork(Map<String, Object> svc) {
        Object nets = svc.get("networks");
        if (nets instanceof Map<?, ?> m && m.containsKey(TRAEFIK_NET)) {
            @SuppressWarnings("unchecked")
            Map<String, Object> mm = (Map<String, Object>) m;
            mm.remove(TRAEFIK_NET);
            log.info("compose transform: dropped {} from a non-web service", TRAEFIK_NET);
        } else if (nets instanceof List<?> l && l.stream().map(String::valueOf).anyMatch(TRAEFIK_NET::equals)) {
            List<String> list = new ArrayList<>(l.stream().map(String::valueOf).toList());
            list.remove(TRAEFIK_NET);
            svc.put("networks", list.isEmpty() ? null : list);
            log.info("compose transform: dropped {} from a non-web service", TRAEFIK_NET);
        }
    }

    private void putTopLevelNetworks(Map<String, Object> root) {
        Map<String, Object> nets = asMap(root.get("networks"));
        if (nets == null) {
            nets = new LinkedHashMap<>();
        }
        nets.put(TRAEFIK_NET, new LinkedHashMap<>(Map.of("external", true)));
        root.put("networks", nets);
    }

    /** Appended to the compose project to name an app's LAN router. */
    public static final String LAN_ROUTER_SUFFIX = "_lan";

    // --- labels --------------------------------------------------------

    private void putWebLabels(Map<String, Object> svc, String project, String host, boolean internalOnly,
                              String lanHost, boolean lanOnly, String sub, String slug) {
        Map<String, Object> labels = labelsAsMap(svc);
        labels.put("traefik.enable", "true");
        labels.put("traefik.docker.network", TRAEFIK_NET);
        String fresh = project + "-fresh";
        // "_" can't appear in a project name (app names are [a-z0-9-]), so this can never be another app's router;
        // AppActivity folds its traffic back into the app, or a LAN-only app would look idle and be stopped.
        String lanRouter = project + AppComposeBuilder.LAN_ROUTER_SUFFIX;
        if (internalOnly) {
            // behind the edge: one plain-HTTP router on the node's own Traefik. The edge decides which
            // listener a host may arrive on (a LAN host only on the LAN listener), so the node just
            // has to know both names — a LAN-only app knows only its LAN one.
            String rule = lanOnly ? "Host(`" + lanHost + "`)"
                    : lanHost == null ? "Host(`" + host + "`)"
                    : "Host(`" + host + "`) || Host(`" + lanHost + "`)";
            labels.put("traefik.http.routers." + project + ".rule", rule);
            labels.put("traefik.http.routers." + project + ".entrypoints", "web");
            labels.put("traefik.http.routers." + project + ".middlewares", fresh);
        } else {
            if (!lanOnly) {
                labels.put("traefik.http.routers." + project + ".rule", "Host(`" + host + "`)");
                labels.put("traefik.http.routers." + project + ".entrypoints", "websecure");
                labels.put("traefik.http.routers." + project + ".tls", "true");
                labels.put("traefik.http.routers." + project + ".middlewares", fresh);
            }
            if (lanHost != null) {
                // The LAN router lives only on the LAN entrypoint, which is bound to the LAN address:
                // that listener is the boundary. The CIDR list is a second check on it.
                String r = "traefik.http.routers." + lanRouter;
                labels.put(r + ".rule", "Host(`" + lanHost + "`)");
                labels.put(r + ".entrypoints", props.getLan().getEntrypoint());
                labels.put(r + ".tls", "true");
                labels.put(r + ".tls.certresolver", "le");
                labels.put(r + ".tls.domains[0].main", sub + "." + slug + "." + props.getLan().getDomain());
                labels.put(r + ".tls.domains[0].sans", "*." + sub + "." + slug + "." + props.getLan().getDomain());
                labels.put(r + ".middlewares", fresh + ",lan-only@file");
                labels.put(r + ".service", project);
            }
        }
        labels.put("traefik.http.services." + project + ".loadbalancer.server.port", "");
        // A response with a Last-Modified/ETag but no Cache-Control gets cached by browsers on a
        // heuristic — for a fraction of its age, with no request to the server. A bookmark or a typed
        // URL then opens a stale copy of the page while the app is stopped, never reaching the platform
        // (so nothing wakes the app), and the page's own scripts call an app that isn't there. An
        // already-past Expires makes exactly those responses revalidate on every visit (a cheap 304
        // when nothing changed); responses with an explicit Cache-Control keep theirs, which wins over Expires.
        labels.put("traefik.http.middlewares." + fresh + ".headers.customresponseheaders.Expires",
                "Thu, 01 Jan 1970 00:00:00 GMT");
        // ign-control stamps this on every deployed web container — the per-node
        // Watchtower then rolls it forward on a new image digest (app-compose.tmpl
        // used to carry it).
        labels.put("com.centurylinklabs.watchtower.enable", "true");
        svc.put("labels", labels);
    }

    private void stripTraefikLabels(Map<String, Object> svc) {
        if (!svc.containsKey("labels")) {
            return;
        }
        Map<String, Object> labels = labelsAsMap(svc);
        labels.keySet().removeIf(k -> k.startsWith("traefik."));
        svc.put("labels", labels);
    }

    private Map<String, Object> labelsAsMap(Map<String, Object> svc) {
        Object l = svc.get("labels");
        Map<String, Object> out = new LinkedHashMap<>();
        if (l instanceof Map<?, ?> m) {
            m.forEach((k, v) -> out.put(String.valueOf(k), v == null ? null : String.valueOf(v)));
        } else if (l instanceof List<?> list) {
            for (Object e : list) {
                String s = String.valueOf(e);
                int eq = s.indexOf('=');
                if (eq >= 0) {
                    out.put(s.substring(0, eq), s.substring(eq + 1));
                } else {
                    out.put(s, "");
                }
            }
        }
        return out;
    }

    // --- web service helpers ---------------------------------------------

    private String findWebService(Map<String, Object> services) {
        List<String> web = new ArrayList<>();
        for (var e : services.entrySet()) {
            Map<String, Object> svc = asMap(e.getValue());
            if (svc != null && "true".equals(String.valueOf(labelsAsMap(svc).get(WEB_LABEL)))) {
                web.add(e.getKey());
            }
        }
        if (web.isEmpty()) {
            throw new ComposeSpecException("no web service — mark exactly one service with "
                    + "labels: { " + WEB_LABEL + ": \"true\" }");
        }
        if (web.size() > 1) {
            throw new ComposeSpecException("more than one service is marked " + WEB_LABEL
                    + " (" + String.join(", ", web) + ") — mark exactly one");
        }
        return web.get(0);
    }

    /** Normalise {@code environment:} (list or map form) to a mutable map, stored back on the service. */
    private Map<String, Object> environmentAsMap(Map<String, Object> svc) {
        Object env = svc.get("environment");
        Map<String, Object> out = new LinkedHashMap<>();
        if (env instanceof Map<?, ?> m) {
            m.forEach((k, v) -> out.put(String.valueOf(k), v));
        } else if (env instanceof List<?> list) {
            for (Object o : list) {
                String s = String.valueOf(o);
                int eq = s.indexOf('=');
                if (eq >= 0) {
                    out.put(s.substring(0, eq), s.substring(eq + 1));
                } else {
                    out.put(s, null);
                }
            }
        }
        svc.put("environment", out);
        return out;
    }

    /** Merge the repo's {@code .env} into the web service's environment — the file wins, except {@code PORT}. */
    private void mergeEnvFile(Map<String, Object> svc, Map<String, String> fileEnv) {
        if (fileEnv.isEmpty()) {
            return;
        }
        Map<String, Object> env = environmentAsMap(svc);
        fileEnv.forEach((k, v) -> {
            if (!k.equals("PORT")) {
                env.put(k, v);
            }
        });
    }

    private void ensurePortEnv(Map<String, Object> svc, int webPort) {
        environmentAsMap(svc).putIfAbsent("PORT", String.valueOf(webPort));
        // fill the loadbalancer port now that we know it
        Map<String, Object> labels = labelsAsMap(svc);
        labels.entrySet().stream()
                .filter(en -> en.getKey().endsWith(".loadbalancer.server.port"))
                .forEach(en -> en.setValue(String.valueOf(webPort)));
        svc.put("labels", labels);
    }

    /**
     * Parse {@code KEY=VALUE} lines. {@code #} comments and blank lines skipped;
     * a leading {@code export} is stripped; matching surrounding quotes are
     * removed; an unquoted trailing {@code  # comment} is trimmed. No
     * {@code ${VAR}} expansion — values are literal.
     */
    static Map<String, String> parseEnv(String contents) {
        Map<String, String> out = new LinkedHashMap<>();
        if (contents == null || contents.isBlank()) {
            return out;
        }
        for (String raw : contents.split("\r?\n")) {
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            if (line.startsWith("export ")) {
                line = line.substring(7).strip();
            }
            int eq = line.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = line.substring(0, eq).strip();
            if (!key.matches("[A-Za-z_][A-Za-z0-9_]*")) {
                continue;
            }
            String val = line.substring(eq + 1).strip();
            if (val.length() >= 2
                    && ((val.startsWith("\"") && val.endsWith("\"")) || (val.startsWith("'") && val.endsWith("'")))) {
                val = val.substring(1, val.length() - 1);
            } else {
                int hash = val.indexOf(" #");
                if (hash >= 0) {
                    val = val.substring(0, hash).strip();
                }
            }
            out.put(key, val);
        }
        return out;
    }

    // --- limits -------------------------------------------------------

    @SuppressWarnings("unchecked")
    private void limit(Map<String, Object> svc, double cpus, String memory) {
        Map<String, Object> deploy = (Map<String, Object>) svc.computeIfAbsent("deploy", k -> new LinkedHashMap<>());
        Map<String, Object> resources = (Map<String, Object>) deploy.computeIfAbsent("resources", k -> new LinkedHashMap<>());
        Map<String, Object> limits = new LinkedHashMap<>();
        limits.put("cpus", String.valueOf(cpus));
        limits.put("memory", memory);
        resources.put("limits", limits);
    }

    // --- dump -------------------------------------------------------

    private String dump(Map<String, Object> root) {
        DumperOptions o = new DumperOptions();
        o.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        o.setPrettyFlow(true);
        o.setIndent(2);
        o.setWidth(4096);
        return new Yaml(o).dump(root);
    }

    // --- small helpers -------------------------------------------------

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return o instanceof Map ? (Map<String, Object>) o : null;
    }

    private static Integer intOrNull(Object o) {
        if (o instanceof Integer i) {
            return i;
        }
        try {
            return o == null ? null : Integer.valueOf(o.toString().trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Tiny glob: {@code *} matches any run of characters. Anchored. */
    static boolean globMatch(String pattern, String value) {
        if (pattern.isEmpty()) {
            return false;
        }
        StringBuilder re = new StringBuilder("^");
        for (char c : pattern.toCharArray()) {
            if (c == '*') {
                re.append(".*");
            } else {
                re.append(java.util.regex.Pattern.quote(String.valueOf(c)));
            }
        }
        re.append('$');
        return value.matches(re.toString());
    }
}
