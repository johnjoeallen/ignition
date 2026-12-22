package net.dublinux.ignition.app;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;

/**
 * Settings for an app by (zone, name), independent of any deployment — so they
 * can be set before the first release. Row in {@code app_config}.
 */
@Entity
@Table(name = "app_config")
@IdClass(DeployedApp.Key.class)
public class AppConfig {

    @Id
    @Column(name = "zone_slug")
    private String zone;

    @Id
    private String name;

    /** Minutes of no traffic before the idle sweep stops the app; null = platform default, 0 = never. */
    @Column(name = "idle_ttl_minutes")
    private Integer idleTtlMinutes;

    /** Name as typed at creation (any case/spaces); null = same as {@link #name()}. */
    @Column(name = "display_name")
    private String displayName;

    /** The code repo's visibility: true = public, false = private, null = follow the team default. */
    @Column(name = "repo_public")
    private Boolean repoPublic;

    /** No public hostname: the app answers only on the local network. */
    @Column(name = "lan_only", nullable = false)
    private boolean lanOnly;

    /** No LAN hostname: the app is reached by its public name alone. Never set together with {@link #lanOnly()}. */
    @Column(name = "public_only", nullable = false)
    private boolean publicOnly;

    /** GitHub push mirror for this repo — see {@code MirrorService}. Target is {@code owner/repo}. */
    @Column(name = "mirror_enabled", nullable = false)
    private boolean mirrorEnabled;

    @Column(name = "mirror_target")
    private String mirrorTarget;

    @Column(name = "mirror_state")
    private String mirrorState;

    @Column(name = "mirror_error")
    private String mirrorError;

    @Column(name = "mirror_checked_at")
    private java.time.Instant mirrorCheckedAt;

    @Column(name = "mirror_last_push")
    private java.time.Instant mirrorLastPush;

    protected AppConfig() {
    }

    public AppConfig(String zone, String name, Integer idleTtlMinutes) {
        this.zone = zone;
        this.name = name;
        this.idleTtlMinutes = idleTtlMinutes;
    }

    public String zone() { return zone; }
    public String name() { return name; }
    public Integer idleTtlMinutes() { return idleTtlMinutes; }
    public String displayName() { return displayName; }
    public Boolean repoPublic() { return repoPublic; }
    public void setRepoPublic(Boolean v) { this.repoPublic = v; }
    public void setDisplayName(String displayName) { this.displayName = displayName; }
    public void setIdleTtlMinutes(Integer minutes) { this.idleTtlMinutes = minutes; }

    public boolean lanOnly() { return lanOnly; }
    public boolean publicOnly() { return publicOnly; }

    /** Which addresses the app has; at least one of the two. */
    public void setAccess(boolean remote, boolean local) {
        if (!remote && !local) {
            throw new IllegalArgumentException("an app needs at least one address");
        }
        this.lanOnly = !remote;
        this.publicOnly = !local;
    }

    public boolean mirrorEnabled() { return mirrorEnabled; }
    public String mirrorTarget() { return mirrorTarget; }
    public String mirrorState() { return mirrorState; }
    public String mirrorError() { return mirrorError; }
    public java.time.Instant mirrorCheckedAt() { return mirrorCheckedAt; }
    public java.time.Instant mirrorLastPush() { return mirrorLastPush; }
    public void setMirror(boolean enabled, String target) { this.mirrorEnabled = enabled; this.mirrorTarget = target; }
    public void setMirrorStatus(String state, String error, java.time.Instant lastPush) {
        this.mirrorState = state;
        this.mirrorError = error;
        this.mirrorLastPush = lastPush;
        this.mirrorCheckedAt = java.time.Instant.now();
    }
}
