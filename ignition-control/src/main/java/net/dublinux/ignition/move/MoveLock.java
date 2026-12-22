package net.dublinux.ignition.move;

import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Keeps everything else off a team's containers while it is being moved. Whatever starts, stops, deploys or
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
        TeamIsMoving(String slug) {
            super(slug + " is being moved to another node — try again when the move has finished");
        }
    }

    public interface Hold extends AutoCloseable {
        @Override void close();
    }

    private final JdbcTemplate jdbc;
    private final Set<String> locked = new HashSet<>();
    private final Map<String, Integer> busy = new HashMap<>();
    private final ThreadLocal<String> owner = new ThreadLocal<>();

    public MoveLock(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        if (jdbc != null) {
            String states = Arrays.stream(TeamMove.State.values()).filter(TeamMove.State::locks)
                    .map(s -> "'" + s.name() + "'").collect(Collectors.joining(","));
            locked.addAll(jdbc.queryForList("select zone_slug from team_move where state in (" + states + ")", String.class));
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
        if (locked.contains(slug)) {
            throw new TeamIsMoving(slug);
        }
        busy.merge(slug, 1, Integer::sum);
        return () -> leave(slug);
    }

    private synchronized void leave(String slug) {
        busy.computeIfPresent(slug, (k, n) -> n <= 1 ? null : n - 1);
        notifyAll();
    }

    public synchronized boolean locked(String slug) {
        return locked.contains(slug);
    }

    /** Refuses new operations and waits for running ones. False (and not locked) if they don't finish in time. */
    public synchronized boolean lock(String slug, Duration max) {
        locked.add(slug);
        long deadline = System.nanoTime() + max.toNanos();
        while (busy.containsKey(slug)) {
            long left = (deadline - System.nanoTime()) / 1_000_000;
            if (left <= 0) {
                locked.remove(slug);
                return false;
            }
            try {
                wait(left);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                locked.remove(slug);
                return false;
            }
        }
        return true;
    }

    public synchronized void unlock(String slug) {
        locked.remove(slug);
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
    }
}
