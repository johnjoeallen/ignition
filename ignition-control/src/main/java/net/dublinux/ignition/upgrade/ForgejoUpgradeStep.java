package net.dublinux.ignition.upgrade;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** One line of an upgrade's progress panel. Row in {@code forgejo_upgrade_step}. */
@Entity
@Table(name = "forgejo_upgrade_step")
public class ForgejoUpgradeStep {

    public enum State { PENDING, RUNNING, DONE, FAILED, SKIPPED }

    @Id
    private UUID id;

    @Column(name = "upgrade_id", nullable = false)
    private UUID upgradeId;

    @Column(nullable = false)
    private int seq;

    @Column(name = "step_key", nullable = false)
    private String key;

    @Column(nullable = false)
    private String label;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private State state = State.PENDING;

    @Column(nullable = false)
    private String detail = "";

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    protected ForgejoUpgradeStep() {
    }

    public ForgejoUpgradeStep(UUID upgradeId, int seq, String key, String label) {
        this.id = UUID.randomUUID();
        this.upgradeId = upgradeId;
        this.seq = seq;
        this.key = key;
        this.label = label;
    }

    public UUID id() { return id; }
    public UUID upgradeId() { return upgradeId; }
    public int seq() { return seq; }
    public String key() { return key; }
    public String label() { return label; }
    public State state() { return state; }
    public String detail() { return detail; }

    public void set(State state, String detail) {
        this.state = state;
        if (detail != null) {
            this.detail = detail;
        }
        this.updatedAt = Instant.now();
    }
}
