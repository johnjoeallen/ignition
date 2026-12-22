package net.dublinux.ignition.move;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** One line of a move's progress panel. Row in {@code team_move_step}. */
@Entity
@Table(name = "team_move_step")
public class TeamMoveStep {

    public enum State { RUNNING, DONE, WARNING, FAILED }

    @Id
    private UUID id;

    @Column(name = "move_id", nullable = false)
    private UUID moveId;

    @Column(nullable = false)
    private int seq;

    @Column(name = "step_key", nullable = false)
    private String key;

    @Column(nullable = false)
    private String label;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private State state = State.RUNNING;

    @Column(nullable = false)
    private String detail = "";

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt = Instant.now();

    protected TeamMoveStep() {
    }

    public TeamMoveStep(UUID moveId, int seq, String key, String label) {
        this.id = UUID.randomUUID();
        this.moveId = moveId;
        this.seq = seq;
        this.key = key;
        this.label = label;
    }

    public UUID moveId() { return moveId; }
    public String key() { return key; }
    public String label() { return label; }
    public State state() { return state; }
    public String detail() { return detail; }

    public void set(State state, String detail) {
        this.state = state;
        this.detail = detail == null ? "" : detail;
        this.updatedAt = Instant.now();
    }
}
