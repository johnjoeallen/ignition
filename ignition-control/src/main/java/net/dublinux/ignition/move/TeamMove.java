package net.dublinux.ignition.move;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** One move of a team to another node. Row in {@code team_move}. */
@Entity
@Table(name = "team_move")
public class TeamMove {

    public enum State {
        /** Nothing touched yet. */
        CHECKING, WAITING_FOR_JOBS,
        /** The team is down; its data on the old node is only ever read. Interrupted here = rolled back. */
        STOPPING, COPYING, STARTING, SWITCHING,
        /** Live on the new node, bringing CI and apps up. Interrupted here = carried on. */
        FINISHING,
        /** Live on the new node; the old node still holds everything, waiting for a confirm. */
        MOVED,
        REVERTING,
        /** Back on the old node; the new node still holds its copy. */
        REVERTED,
        /** Deleting the copy that is not live. */
        CONFIRMING, CONFIRMED,
        ROLLING_BACK, ROLLED_BACK, ROLLBACK_FAILED, FAILED, CANCELLED;

        public boolean active() {
            return switch (this) {
                case CHECKING, WAITING_FOR_JOBS, STOPPING, COPYING, STARTING, SWITCHING, FINISHING, REVERTING,
                     CONFIRMING, ROLLING_BACK -> true;
                default -> false;
            };
        }

        /** Nothing else may touch the team's containers. */
        public boolean locks() {
            return active() && this != CHECKING && this != WAITING_FOR_JOBS;
        }
    }

    @Id
    private UUID id;

    @Column(name = "zone_slug", nullable = false)
    private String zone;

    @Column(name = "from_node", nullable = false)
    private String fromNode;

    @Column(name = "to_node", nullable = false)
    private String toNode;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private State state = State.CHECKING;

    @Column(nullable = false)
    private String message = "";

    @Column(nullable = false)
    private String volumes = "";

    @Column(name = "created_volumes", nullable = false)
    private String createdVolumes = "";

    @Column(name = "from_containers", nullable = false)
    private String fromContainers = "";

    @Column(name = "to_containers", nullable = false)
    private String toContainers = "";

    @Column(name = "kept_node")
    private String keptNode;

    @Column(name = "started_at", nullable = false)
    private Instant startedAt = Instant.now();

    @Column(name = "finished_at")
    private Instant finishedAt;

    protected TeamMove() {
    }

    public TeamMove(String zone, String fromNode, String toNode) {
        this.id = UUID.randomUUID();
        this.zone = zone;
        this.fromNode = fromNode;
        this.toNode = toNode;
    }

    public UUID id() { return id; }
    public String zone() { return zone; }
    public String fromNode() { return fromNode; }
    public String toNode() { return toNode; }
    public State state() { return state; }
    public String message() { return message; }
    public List<String> volumes() { return lines(volumes); }
    public List<String> createdVolumes() { return lines(createdVolumes); }
    public List<String> fromContainers() { return lines(fromContainers); }
    public List<String> toContainers() { return lines(toContainers); }
    public String keptNode() { return keptNode; }
    public Instant startedAt() { return startedAt; }

    public void setState(State state, String message) {
        this.state = state;
        this.message = message == null ? "" : message;
        this.finishedAt = state.active() ? null : Instant.now();
    }
    public void setVolumes(List<String> v) { this.volumes = String.join("\n", v); }
    public void setCreatedVolumes(List<String> v) { this.createdVolumes = String.join("\n", v); }
    public void setFromContainers(List<String> v) { this.fromContainers = String.join("\n", v); }
    public void setToContainers(List<String> v) { this.toContainers = String.join("\n", v); }
    public void setKeptNode(String v) { this.keptNode = v; }

    private static List<String> lines(String s) {
        return s.lines().filter(l -> !l.isBlank()).toList();
    }
}
