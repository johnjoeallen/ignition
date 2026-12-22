package net.dublinux.ignition.move;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/** What a move writes down, including the one statement that changes which node a team lives on. */
@Component
public class MoveStore {

    private final TeamMoveRepository moves;
    private final TeamMoveStepRepository steps;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public MoveStore(TeamMoveRepository moves, TeamMoveStepRepository steps, JdbcTemplate jdbc, TransactionTemplate tx) {
        this.moves = moves;
        this.steps = steps;
        this.jdbc = jdbc;
        this.tx = tx;
    }

    public void save(TeamMove m) {
        moves.save(m);
    }

    public Optional<TeamMove> find(UUID id) {
        return moves.findById(id);
    }

    public Optional<TeamMove> last(String slug) {
        return moves.findFirstByZoneOrderByStartedAtDesc(slug);
    }

    public List<TeamMove> active() {
        return moves.findByStateIn(Arrays.stream(TeamMove.State.values()).filter(TeamMove.State::active).toList());
    }

    /**
     * The team now lives on {@code node}. {@code zone.node_name} is not updatable through the entity, so a
     * stale {@code Zone} saved by some other request can never undo this.
     */
    public void switchNode(String slug, String node) {
        tx.executeWithoutResult(s -> {
            jdbc.update("update zone set node_name = ? where slug = ?", node, slug);
            jdbc.update("update app set node_name = ? where zone_slug = ?", node, slug);
            jdbc.update("update app_dev set node_name = ? where zone_slug = ?", node, slug);
        });
    }

    public boolean backedUpSince(String slug, java.time.Instant since) {
        return Boolean.TRUE.equals(jdbc.queryForObject("select exists (select 1 from backup_run where zone_slug = ? and op = 'BACKUP'"
                + " and state = 'DONE' and finished_at > ?)", Boolean.class, slug, java.sql.Timestamp.from(since)));
    }

    public List<TeamMoveStep> steps(UUID move) {
        return steps.findByMoveIdOrderBySeq(move);
    }

    public void saveStep(TeamMoveStep s) {
        steps.save(s);
    }
}
