package net.dublinux.ignition.backup;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** One backup or restore, as it goes. Row in {@code backup_run}. */
public class BackupRun {

    public enum Op { BACKUP, RESTORE }

    /** ATTENTION: it failed and the team could not be started again (or put back) — "Try again" repeats that part. */
    public enum State {
        QUEUED, RUNNING, DONE, FAILED, ATTENTION;

        public boolean active() {
            return this == QUEUED || this == RUNNING;
        }
    }

    public static final String PLATFORM = "_platform";

    public final UUID id;
    public final Op op;
    public final String kind;
    public final String slug;
    public String dir;
    public State state = State.QUEUED;
    public String message = "waiting its turn";
    public List<String> volumes = List.of();
    public List<String> stopped = List.of();
    public List<String> created = List.of();
    public String safetyDir;
    public Instant startedAt = Instant.now();
    public Instant finishedAt;

    public BackupRun(UUID id, Op op, String kind, String slug) {
        this.id = id;
        this.op = op;
        this.kind = kind;
        this.slug = slug;
    }

    public boolean platform() {
        return PLATFORM.equals(slug);
    }
}
