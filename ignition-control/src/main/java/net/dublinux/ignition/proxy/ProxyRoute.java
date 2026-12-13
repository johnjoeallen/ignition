package net.dublinux.ignition.proxy;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/**
 * One published target: {@code <name>.proxy.<BASE_DOMAIN>} -> {@code scheme://host:port}.
 * Row in {@code proxy_route}.
 */
@Entity
@Table(name = "proxy_route")
public class ProxyRoute {

    public enum Access { PUBLIC, IP_ALLOWLIST, BASIC }

    @Id
    private String name;

    @Column(nullable = false)
    private String scheme;

    @Column(nullable = false)
    private String host;

    @Column(nullable = false)
    private int port;

    /** Send the visitor's Host header to the target instead of the target's own. */
    @Column(name = "pass_host_header", nullable = false)
    private boolean passHostHeader;

    /** Don't verify the target's TLS certificate (an internal CA the controller doesn't trust). */
    @Column(name = "insecure_tls", nullable = false)
    private boolean insecureTls;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Access access = Access.IP_ALLOWLIST;

    /** Comma-separated CIDRs for {@link Access#IP_ALLOWLIST}. */
    @Column(name = "allow_cidrs")
    private String allowCidrs;

    @Column(name = "basic_user")
    private String basicUser;

    /** bcrypt hash — the password itself is never stored. */
    @Column(name = "basic_hash")
    private String basicHash;

    private String description;

    @Column(name = "created_at", insertable = false, updatable = false)
    private Instant createdAt;

    protected ProxyRoute() {
    }

    public ProxyRoute(String name, String scheme, String host, int port) {
        this.name = name;
        this.scheme = scheme;
        this.host = host;
        this.port = port;
    }

    public String name() { return name; }
    public String scheme() { return scheme; }
    public String host() { return host; }
    public int port() { return port; }
    public boolean passHostHeader() { return passHostHeader; }
    public boolean insecureTls() { return insecureTls; }
    public Access access() { return access; }
    public String allowCidrs() { return allowCidrs; }
    public String basicUser() { return basicUser; }
    public String basicHash() { return basicHash; }
    public String description() { return description; }
    public Instant createdAt() { return createdAt; }

    public String targetUrl() {
        String h = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
        return scheme + "://" + h + ":" + port;
    }

    public void setPassHostHeader(boolean v) { this.passHostHeader = v; }
    public void setInsecureTls(boolean v) { this.insecureTls = v; }
    public void setAccess(Access v) { this.access = v; }
    public void setAllowCidrs(String v) { this.allowCidrs = v; }
    public void setBasic(String user, String hash) { this.basicUser = user; this.basicHash = hash; }
    public void setDescription(String v) { this.description = v; }
}
