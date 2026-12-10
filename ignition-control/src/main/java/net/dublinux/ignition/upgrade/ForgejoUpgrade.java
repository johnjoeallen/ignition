package net.dublinux.ignition.upgrade;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** One attempt to move a team's Forgejo to a newer LTS image. Row in {@code forgejo_upgrade}. */
@Entity
@Table(name = "forgejo_upgrade")
public class ForgejoUpgrade {

    public enum State {
        /** WAITING_FOR_JOBS: queued until the team's CI sandbox is idle (nothing has been touched yet). */
        PRECHECK, WAITING_FOR_JOBS, BACKING_UP, UPGRADING, VERIFYING, DONE, ROLLING_BACK, ROLLED_BACK, ROLLBACK_FAILED, FAILED, CANCELLED;

        /** Still running (or interrupted mid-way) — the team's git must not be touched by anything else. */
        public boolean active() {
            return this == PRECHECK || this == WAITING_FOR_JOBS || this == BACKING_UP || this == UPGRADING || this == VERIFYING || this == ROLLING_BACK;
        }
    }

    @Id
    private UUID id;

    @Column(name = "zone_slug", nullable = false)
    private String zone;

    @Column(name = "from_image", nullable = false)
    private String fromImage;

    @Column(name = "to_image", nullable = false)
    private String toImage;

    @Column(name = "from_image_id")
    private String fromImageId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private State state = State.PRECHECK;

    @Column(nullable = false)
    private String message = "";

    @Column(name = "restore_volume", nullable = false)
    private String restoreVolume;

    /** The cold copy of the data volume completed — safe to roll back to. */
    @Column(name = "restore_ready", nullable = false)
    private boolean restoreReady = false;

    /** The restore volume still exists (cleared once it has been deleted). */
    @Column(name = "restore_kept", nullable = false)
    private boolean restoreKept = true;

    @Column(nullable = false)
    private boolean acknowledged = false;

    @Column(name = "started_at", nullable = false)
    private Instant startedAt = Instant.now();

    @Column(name = "finished_at")
    private Instant finishedAt;

    protected ForgejoUpgrade() {
    }

    public ForgejoUpgrade(String zone, String fromImage, String toImage, String restoreVolume) {
        this.id = UUID.randomUUID();
        this.zone = zone;
        this.fromImage = fromImage;
        this.toImage = toImage;
        this.restoreVolume = restoreVolume;
    }

    public UUID id() { return id; }
    public String zone() { return zone; }
    public String fromImage() { return fromImage; }
    public String toImage() { return toImage; }
    public String fromImageId() { return fromImageId; }
    public void setFromImageId(String v) { this.fromImageId = v; }
    public State state() { return state; }
    public String message() { return message; }
    public String restoreVolume() { return restoreVolume; }
    public boolean restoreReady() { return restoreReady; }
    public boolean restoreKept() { return restoreKept; }
    public boolean acknowledged() { return acknowledged; }
    public void setAcknowledged(boolean v) { this.acknowledged = v; }
    public Instant startedAt() { return startedAt; }
    public Instant finishedAt() { return finishedAt; }

    public void setState(State state, String message) {
        this.state = state;
        this.message = message == null ? "" : message;
        if (!state.active()) {
            this.finishedAt = Instant.now();
        }
    }
    public void setRestoreReady(boolean v) { this.restoreReady = v; }
    public void setRestoreKept(boolean v) { this.restoreKept = v; }
}
