package net.dublinux.ignition.zone;

import java.time.Instant;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** One team's isolated stack, assigned 1:1 to a node. Row in {@code zone}. */
@Entity
@Table(name = "zone")
public class Zone {

    public enum Visibility { PUBLIC, PRIVATE }

    @Id
    private String slug;

    @Column(name = "node_name", nullable = false)
    private String node;

    @Column(name = "base_domain", nullable = false)
    private String baseDomain;

    @Column(name = "zone_cpus", nullable = false)
    private double zoneCpus;

    @Column(name = "zone_mem_gb", nullable = false)
    private double zoneMemGb;

    @Column(name = "git_host", nullable = false)
    private String gitHost;

    @Column(name = "forgejo_url", nullable = false)
    private String forgejoUrl;

    @Column(name = "apps_base", nullable = false)
    private String appsBase;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Visibility visibility = Visibility.PUBLIC;

    /** The Forgejo / runner images this team runs — changed only by a successful upgrade. */
    @Column(name = "forgejo_image", nullable = false)
    private String forgejoImage = "codeberg.org/forgejo/forgejo:11";

    @Column(name = "runner_image", nullable = false)
    private String runnerImage = "code.forgejo.org/forgejo/runner:13";

    @Column(name = "git_public", nullable = false)
    private boolean gitPublic = false;

    @Column(name = "repo_default_public", nullable = false)
    private boolean repoDefaultPublic = false;

    @Column(name = "last_activity", nullable = false)
    private Instant lastActivity = Instant.now();

    @Column(name = "created_by")
    private java.util.UUID createdBy;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt = Instant.now();

    protected Zone() {
    }

    public Zone(String slug, String node, String baseDomain, double zoneCpus, double zoneMemGb,
               String gitHost, String forgejoUrl, String appsBase) {
        this.slug = slug;
        this.node = node;
        this.baseDomain = baseDomain;
        this.zoneCpus = zoneCpus;
        this.zoneMemGb = zoneMemGb;
        this.gitHost = gitHost;
        this.forgejoUrl = forgejoUrl;
        this.appsBase = appsBase;
    }

    public String slug() { return slug; }
    public String node() { return node; }
    public String baseDomain() { return baseDomain; }
    public double zoneCpus() { return zoneCpus; }
    public double zoneMemGb() { return zoneMemGb; }
    public String gitHost() { return gitHost; }
    public String forgejoUrl() { return forgejoUrl; }
    public String appsBase() { return appsBase; }
    public Visibility visibility() { return visibility; }
    public String forgejoImage() { return forgejoImage; }
    public String runnerImage() { return runnerImage; }
    public void setForgejoImage(String v) { this.forgejoImage = v; }
    public void setRunnerImage(String v) { this.runnerImage = v; }
    /** Anonymous visitors may browse this team's Forgejo (its public repos only). */
    public boolean gitPublic() { return gitPublic; }
    /** A newly created repo starts public (true) or private (false). */
    public boolean repoDefaultPublic() { return repoDefaultPublic; }
    public void setGitPublic(boolean v) { this.gitPublic = v; }
    public void setRepoDefaultPublic(boolean v) { this.repoDefaultPublic = v; }
    public Instant lastActivity() { return lastActivity; }

    public java.util.UUID createdBy() { return createdBy; }

    public void setFootprint(double cpus, double memGb) { this.zoneCpus = cpus; this.zoneMemGb = memGb; }
    public void setNode(String node) { this.node = node; }
    public void setVisibility(Visibility visibility) { this.visibility = visibility; }
    public void setCreatedBy(java.util.UUID createdBy) { this.createdBy = createdBy; }
    public void touch() { this.lastActivity = Instant.now(); }
}
