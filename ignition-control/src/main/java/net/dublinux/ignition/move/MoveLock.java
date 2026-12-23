package net.dublinux.ignition.move;

import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Keeps everything else off a team's containers while it is being moved, backed up or restored. Whatever starts, stops, deploys or
 * recreates them does it inside {@link #enter}, which refuses while the team is locked; {@link #lock} first
 * waits for the ones already under way. The move itself runs inside {@link #asOwner}.
 *
 * <p>One control plane, so the lock lives in memory; at startup it is taken again for any move that was
 * interrupted, before anything can serve a request.
 */
@Component
public class MoveLock {

    /** Another operation was refused because the team is moving. */
    public static class TeamIsMoving extends IllegalStateException {
        TeamIsMoving(String slug, String who) {
            super(slug + " is being " + who + " — try again when that has finished");
        }
    }

    /** A change was refused because the app is being moved to another team. */
    public static class ProjectIsMoving extends IllegalStateException {
        private final String slug;

        ProjectIsMoving(String slug, String message) {
            super(message);
            this.slug = slug;
        }

        public String slug() {
            return slug;
        }
    }

    public interface Hold extends AutoCloseable {
        @Override void close();
    }

    private final JdbcTemplate jdbc;
    /** Who holds the lock, also worded for "is being …". */
    public static final String MOVE = "moved to another node";
    public static final String BACKUP = "backed up or restored";
    public static final String PROJECT = "having a project moved";
    /** States of a {@code project_move} during which its source is frozen and both teams must stay put. */
    private static final String PROJECT_OPEN = "'RUNNING','SWITCHED','REVERTING','CONFIRMING','CLEANUP_FAILED'";

    /** Team to holder. */
    private final Map<String, String> locked = new HashMap<>();
    private final Map<String, Integer> busy = new HashMap<>();
    private final ThreadLocal<String> owner = new ThreadLocal<>();

    public MoveLock(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        if (jdbc != null) {
            String states = Arrays.stream(TeamMove.State.values()).filter(TeamMove.State::locks)
                    .map(s -> "'" + s.name() + "'").collect(Collectors.joining(","));
            jdbc.queryForList("select zone_slug from team_move where state in (" + states + ")", String.class)
                    .forEach(z -> locked.put(z, MOVE));
            jdbc.queryForList("select from_zone from project_move where state in ('RUNNING','REVERTING') union "
                            + "select to_zone from project_move where state in ('RUNNING','REVERTING')", String.class)
                    .forEach(z -> locked.put(z, PROJECT));
        }
    }

    /** Locks nothing and refuses nothing — for tests of things that have no moves. */
    public static MoveLock none() {
        return new MoveLock(null);
    }

    public synchronized Hold enter(String slug) {
        if (slug.equals(owner.get())) {
            return () -> { };
        }
        if (locked.containsKey(slug)) {
            throw new TeamIsMoving(slug, locked.get(slug));
        }
        busy.merge(slug, 1, Integer::sum);
        return () -> leave(slug);
    }

    private synchronized void leave(String slug) {
        busy.computeIfPresent(slug, (k, n) -> n <= 1 ? null : n - 1);
        notifyAll();
    }

    public synchronized boolean locked(String slug) {
        return locked.containsKey(slug);
    }

    /**
     * Refuses new operations and waits for running ones, and for another holder. False (and not locked by this
     * caller) if they don't finish in time. Taking a lock {@code who} already holds succeeds: a restart takes it back.
     */
    public synchronized boolean lock(String slug, String who, Duration max) {
        long deadline = System.nanoTime() + max.toNanos();
        while (true) {
            boolean free = locked.putIfAbsent(slug, who) == null || who.equals(locked.get(slug));
            if (free && !busy.containsKey(slug)) {
                return true;
            }
            long left = (deadline - System.nanoTime()) / 1_000_000;
            try {
                if (left > 0) {
                    wait(left);
                    continue;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            unlock(slug, who);
            return false;
        }
    }

    /** Does nothing if someone else holds it. */
    public synchronized void unlock(String slug, String who) {
        locked.remove(slug, who);
        notifyAll();
    }

    public void asOwner(String slug, Runnable work) {
        String before = owner.get();
        owner.set(slug);
        try {
            work.run();
        } finally {
            owner.set(before);
        }
    }

    /**
     * Refuses to deploy, start, stop, delete or release an app that is being moved between teams: in the team it
     * came from (its copy there is what a revert goes back to), and while the move runs, in the team it goes to.
     */
    public void requireNotMoving(String slug, String app) {
        if (jdbc == null) {
            return;
        }
        String name = app.replaceFirst("-pr-\\d+$", "");
        var to = jdbc.queryForList("select to_zone from project_move where app = ? and ((from_zone = ? and state in ("
                + PROJECT_OPEN + ")) or (to_zone = ? and state in ('RUNNING','REVERTING')))", String.class, name, slug, slug);
        if (!to.isEmpty()) {
            throw new ProjectIsMoving(slug, name + " is being moved to " + to.get(0)
                    + " — confirm or revert the move (Project moves page) before changing it");
        }
    }

    /**
     * Refuses something that would strand or outdate the copy a finished move keeps on the other node
     * (destroying the team, upgrading its Forgejo), or that must not overlap a move at all.
     */
    public void requireSettled(String slug, String what) {
        if (jdbc == null) {
            return;
        }
        String states = Arrays.stream(TeamMove.State.values()).filter(TeamMove.State::active)
                .map(s -> "'" + s.name() + "'").collect(Collectors.joining(","));
        Integer n = jdbc.queryForObject("select count(*) from team_move where zone_slug = ? and (kept_node is not null"
                + " or state in (" + states + ",'ROLLBACK_FAILED'))", Integer.class, slug);
        if (n != null && n > 0) {
            throw new IllegalStateException("can't " + what + " " + slug + " yet: its move to another node is unfinished."
                    + " Confirm the move (or finish it) on the Teams page first");
        }
        Integer projects = jdbc.queryForObject("select count(*) from project_move where (from_zone = ? or to_zone = ?)"
                + " and state in (" + PROJECT_OPEN + ")", Integer.class, slug, slug);
        if (projects != null && projects > 0) {
            throw new IllegalStateException("can't " + what + " " + slug + " yet: a project move to or from it is"
                    + " unfinished. Confirm or revert it on the Project moves page first");
        }
    }
}
