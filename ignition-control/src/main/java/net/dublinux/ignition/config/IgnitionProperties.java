package net.dublinux.ignition.config;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Everything the operator sets. Bound from {@code application.yml} / env
 * ({@code IGNITION_*}, or the legacy {@code IGN_*} / {@code BASE_DOMAIN} via
 * {@code application.yml}).
 */
@ConfigurationProperties(prefix = "ignition")
public class IgnitionProperties {

    /** Apex the install is hosted on, e.g. {@code ignition.example}. */
    private String baseDomain = "ignition.example";

    /**
     * Ephemeral scratch dir for files external tools read (rendered compose,
     * runner config, Traefik dynamic snippets). Regenerated from the DB; safe
     * to wipe.
     */
    private Path workDir = Path.of("../work");

    /** 32 bytes base64 — AES-GCM key for {@code zone_secret} values. */
    private String secretKey = "";

    /**
     * A platform-wide secret UUID, combined with a user's own id when
     * deriving their per-user secret key ({@code UserSecretCipher}) — without
     * it, that derivation was PBKDF2 over the user's UUID alone, which is
     * sitting right there in the same database row it protects, so a
     * {@code pg_dump} alone (no app config) was enough to brute-force every
     * user's git password/PAT. This value lives only in config, never in the
     * database, so leaking the DB alone no longer leaks the means to decrypt it.
     */
    private String userSecretPepper = "";

    /** Public origin, e.g. {@code https://ignition.example} — used to build email links. */
    private String publicUrl = "http://localhost:8790";

    /** Skip TLS verification when calling a zone's Forgejo (pre-cert). */
    private boolean insecureTls = false;

    /**
     * Whether every team's org and its repos are private (git-clone/browse
     * requires an org membership + login) or public (anyone who resolves the
     * host can clone with no authentication at all). Platform-wide, not
     * per-team — a corporate deployment wants this true; the original design
     * defaulted to public on the reasoning that "no SSO, so private just
     * hides work from teammates" — true for a same-team view, but it also
     * means literally anyone on the network can clone, which isn't
     * acceptable outside a fully trusted/isolated demo. Defaults true now.
     */
    private boolean privateRepos = true;

    /**
     * Recreate every zone's stack (compose {@code down} + {@code up -d}, never
     * {@code -v}) once on startup — how a compose/label/image change (e.g. a
     * new Traefik router label) reaches zones that are already running,
     * without a manual per-zone step. Off by default (a routine restart
     * shouldn't cause zone downtime); {@code update-and-run.sh} turns it on
     * for its own run. Never touches a volume, so no zone data (Forgejo repos,
     * its host keys, the DB-stored tokens/PATs) is at risk either way.
     */
    private boolean recreateZonesOnStart = false;

    private final Sweep sweep = new Sweep();
    private final Cleanup cleanup = new Cleanup();
    private final Quotas quotas = new Quotas();
    private final Services services = new Services();
    private final Proxy proxy = new Proxy();
    private final Forgejo forgejo = new Forgejo();
    private final Mirror mirror = new Mirror();
    private final Lan lan = new Lan();

    /**
     * A second, real domain whose names answer only on the LAN listener (LAN-ACCESS-DESIGN.md). Blank
     * domain = the feature is off. The block is the listener (an entrypoint bound to the LAN address);
     * the CIDR list is defence in depth on that listener.
     */
    public static class Lan {
        private String domain = "";
        /** Source ranges the LAN listener accepts. */
        private String cidrs = "10.0.0.0/8,172.16.0.0/12,192.168.0.0/16";
        /** The Traefik entrypoint bound to the LAN address. */
        private String entrypoint = "lan";

        public String getDomain() { return domain; }
        public void setDomain(String v) { this.domain = v == null ? "" : v.strip().toLowerCase(java.util.Locale.ROOT); }
        public String getCidrs() { return cidrs; }
        public void setCidrs(String v) { this.cidrs = v == null ? "" : v.strip(); }
        public String getEntrypoint() { return entrypoint; }
        public void setEntrypoint(String v) { this.entrypoint = v; }
        public boolean enabled() { return !domain.isBlank(); }
    }

    /** GitHub push mirror (GITHUB-MIRROR-DESIGN.md). Off until the platform admin turns the feature on. */
    public static class Mirror {
        private boolean enabled = false;
        /** The git host mirrors push to. github.com only for now. */
        private String host = "github.com";
        /** {@code https} for GitHub; a test or internal git server may differ. */
        private String scheme = "https";
        /** Username paired with the token for clone and push; GitHub accepts any non-empty one. */
        private String cloneUser = "x-access-token";
        /** GitHub's API, asked about a token when a push fails; blank = don't ask (a non-GitHub host). */
        private String apiUrl = "https://api.github.com";
        /** Forgejo's fallback push interval; pushes also happen on every commit. */
        private String interval = "8h0m0s";
        /** Warn this many days before the token's recorded expiry. */
        private int expiryWarnDays = 14;

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean v) { this.enabled = v; }
        public String getScheme() { return scheme; }
        public void setScheme(String v) { this.scheme = v; }
        public String getApiUrl() { return apiUrl; }
        public void setApiUrl(String v) { this.apiUrl = v; }
        public String getCloneUser() { return cloneUser; }
        public void setCloneUser(String v) { this.cloneUser = v; }
        public String getHost() { return host; }
        public void setHost(String v) { this.host = v; }
        public String getInterval() { return interval; }
        public void setInterval(String v) { this.interval = v; }
        public int getExpiryWarnDays() { return expiryWarnDays; }
        public void setExpiryWarnDays(int v) { this.expiryWarnDays = v; }
    }

    /** The daily removal of old builds ({@code BuildCleaner}). */
    public static class Cleanup {
        private boolean enabled = true;
        /** How many of a repo's newest release images stay in the registry. */
        private int keepReleases = 5;
        /** Other pipeline images (per commit, per main build) stay this long in the registry. */
        private Duration keepBuilds = Duration.ofDays(7);
        /** Build cache and unused images in a team's build engine stay this long. */
        private Duration keepCache = Duration.ofHours(24);

        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean v) { this.enabled = v; }
        public int getKeepReleases() { return keepReleases; }
        public void setKeepReleases(int v) { this.keepReleases = v; }
        public Duration getKeepBuilds() { return keepBuilds; }
        public void setKeepBuilds(Duration v) { this.keepBuilds = v; }
        public Duration getKeepCache() { return keepCache; }
        public void setKeepCache(Duration v) { this.keepCache = v; }
    }

    public static class Sweep {
        /** Default idle time before an app with no traffic is stopped (per-app override on the app). */
        private Duration ttl = Duration.ofHours(24);
        /** How often the sweeper runs. */
        private Duration interval = Duration.ofMinutes(5);

        public Duration getTtl() { return ttl; }
        public void setTtl(Duration ttl) { this.ttl = ttl; }
        public Duration getInterval() { return interval; }
        public void setInterval(Duration interval) { this.interval = interval; }
    }

    /** Which Forgejo / runner images teams run, and which Forgejo lines an upgrade may move to. */
    public static class Forgejo {
        /**
         * The Forgejo <b>LTS</b> lines an upgrade may target, oldest first. The last entry is the target
         * and what a new team starts on. A team can only ever be moved to an entry in this list, so a
         * non-LTS tag is unreachable from the console. Add the next LTS here to offer it.
         */
        private java.util.List<String> ltsLines = new java.util.ArrayList<>(
                java.util.List.of("codeberg.org/forgejo/forgejo:15.0"));
        /** The runner image a new team starts on. */
        private String runnerImage = "code.forgejo.org/forgejo/runner:13";
        /** How long a successful upgrade's restore point is kept before it is deleted. */
        private int restorePointDays = 7;
        /** How long an upgrade waits for a team's running CI jobs to finish before giving up (nothing is changed). */
        private Duration idleWait = Duration.ofMinutes(30);

        public java.util.List<String> getLtsLines() { return ltsLines; }
        public void setLtsLines(java.util.List<String> v) { this.ltsLines = v; }
        public String getRunnerImage() { return runnerImage; }
        public void setRunnerImage(String v) { this.runnerImage = v; }
        public Duration getIdleWait() { return idleWait; }
        public void setIdleWait(Duration v) { this.idleWait = v; }
        public int getRestorePointDays() { return restorePointDays; }
        public void setRestorePointDays(int v) { this.restorePointDays = v; }
        /** The image a new team starts on, and an upgrade's target: the newest LTS line. */
        public String targetImage() { return ltsLines.get(ltsLines.size() - 1); }
    }

    /** Per-zone resource limits used for node capacity accounting. */
    public static class Quotas {
        private double cpuForgejo = 1.0;
        private String memForgejo = "1g";
        private double cpuDind = 2.0;
        private String memDind = "4g";
        private double cpuRunner = 1.0;
        private String memRunner = "2g";
        private double cpuApp = 1.0;
        private String memApp = "1g";
        /** Per dependent service (a DB/cache/queue declared in an app's compose.yaml). */
        private double cpuSvc = 0.5;
        private String memSvc = "512m";
        private int runnerCapacity = 4;

        public double getCpuForgejo() { return cpuForgejo; }
        public void setCpuForgejo(double v) { this.cpuForgejo = v; }
        public String getMemForgejo() { return memForgejo; }
        public void setMemForgejo(String v) { this.memForgejo = v; }
        public double getCpuDind() { return cpuDind; }
        public void setCpuDind(double v) { this.cpuDind = v; }
        public String getMemDind() { return memDind; }
        public void setMemDind(String v) { this.memDind = v; }
        public double getCpuRunner() { return cpuRunner; }
        public void setCpuRunner(double v) { this.cpuRunner = v; }
        public String getMemRunner() { return memRunner; }
        public void setMemRunner(String v) { this.memRunner = v; }
        public double getCpuApp() { return cpuApp; }
        public void setCpuApp(double v) { this.cpuApp = v; }
        public String getMemApp() { return memApp; }
        public void setMemApp(String v) { this.memApp = v; }
        public double getCpuSvc() { return cpuSvc; }
        public void setCpuSvc(double v) { this.cpuSvc = v; }
        public String getMemSvc() { return memSvc; }
        public void setMemSvc(String v) { this.memSvc = v; }
        public int getRunnerCapacity() { return runnerCapacity; }
        public void setRunnerCapacity(int v) { this.runnerCapacity = v; }
    }

    /**
     * App-deployment policy for the multi-service ({@code compose.yaml}) path.
     * The compose transform ({@code AppComposeBuilder}) is the real security
     * boundary; this is the one knob on top of it.
     */
    public static class Services {
        /**
         * Image repositories a dependent service may NOT use — glob patterns
         * matched against the image ref with the tag/digest stripped (e.g.
         * {@code "docker.io/library/*"}, {@code "*mcr.microsoft.com*"}). Empty
         * by default: any image is allowed. A leaked/known-bad image is blocked
         * here; CVE-database scanning is the intended automated layer on top.
         */
        private List<String> blockedImages = new ArrayList<>();

        public List<String> getBlockedImages() { return blockedImages; }
        public void setBlockedImages(List<String> v) { this.blockedImages = v; }
    }

    /**
     * Published routes ({@code <name>.proxy.<BASE_DOMAIN>} to any host:port). Loopback,
     * link-local and bare container names are always refused; these are on top of that.
     */
    public static class Proxy {
        /** Ranges a route may never point at — the WireGuard range, the control plane's own network. */
        private List<String> denyCidrs = new ArrayList<>();
        /** If set, targets must be inside one of these; empty = any address not denied. */
        private List<String> allowCidrs = new ArrayList<>();

        public List<String> getDenyCidrs() { return denyCidrs; }
        public void setDenyCidrs(List<String> v) { this.denyCidrs = v; }
        public List<String> getAllowCidrs() { return allowCidrs; }
        public void setAllowCidrs(List<String> v) { this.allowCidrs = v; }
    }

    public String getBaseDomain() { return baseDomain; }
    public void setBaseDomain(String baseDomain) { this.baseDomain = baseDomain; }
    public Path getWorkDir() { return workDir; }
    public void setWorkDir(Path workDir) { this.workDir = workDir; }
    public String getSecretKey() { return secretKey; }
    public void setSecretKey(String secretKey) { this.secretKey = secretKey; }
    public String getUserSecretPepper() { return userSecretPepper; }
    public void setUserSecretPepper(String v) { this.userSecretPepper = v; }
    public String getPublicUrl() { return publicUrl; }
    public void setPublicUrl(String publicUrl) { this.publicUrl = publicUrl; }
    public boolean isInsecureTls() { return insecureTls; }
    public void setInsecureTls(boolean insecureTls) { this.insecureTls = insecureTls; }
    public boolean isPrivateRepos() { return privateRepos; }
    public void setPrivateRepos(boolean v) { this.privateRepos = v; }
    public boolean isRecreateZonesOnStart() { return recreateZonesOnStart; }
    public void setRecreateZonesOnStart(boolean v) { this.recreateZonesOnStart = v; }
    public Sweep getSweep() { return sweep; }
    public Cleanup getCleanup() { return cleanup; }
    public Quotas getQuotas() { return quotas; }
    public Forgejo getForgejo() { return forgejo; }
    public Mirror getMirror() { return mirror; }
    public Lan getLan() { return lan; }
    public Services getServices() { return services; }
    public Proxy getProxy() { return proxy; }

    public Path zoneWorkDir(String slug) { return workDir.resolve("zones").resolve(slug); }
    public Path appWorkDir(String slug) { return zoneWorkDir(slug).resolve("apps"); }
    public Path controlDynamicDir() { return workDir.resolve("control").resolve("dynamic"); }
}
