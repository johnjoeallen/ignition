package net.dublinux.ignition.backup;

import java.sql.Timestamp;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

@Component
public class BackupStore {

    /** Where backups go. {@code nightlyAt} is HH:mm in the server's time, or null for none. */
    public record Settings(String node, String ssh, String path, String nightlyAt, int keep, LocalDate lastNightlyOn) {

        public Settings ranOn(LocalDate day) {
            return new Settings(node, ssh, path, nightlyAt, keep, day);
        }
    }

    private final JdbcTemplate jdbc;

    public BackupStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<Settings> settings() {
        return jdbc.query("select * from backup_settings", (r, i) -> new Settings(r.getString("node_name"), r.getString("ssh"), r.getString("path"),
                r.getString("nightly_at"), r.getInt("keep"), r.getObject("last_nightly_on", LocalDate.class))).stream().findFirst();
    }

    public void save(Settings s) {
        jdbc.update("""
                insert into backup_settings (id, node_name, ssh, path, nightly_at, keep, last_nightly_on) values (1,?,?,?,?,?,?)
                on conflict (id) do update set node_name = excluded.node_name, ssh = excluded.ssh, path = excluded.path,
                nightly_at = excluded.nightly_at, keep = excluded.keep, last_nightly_on = excluded.last_nightly_on""",
                s.node(), s.ssh(), s.path(), s.nightlyAt(), s.keep(), s.lastNightlyOn());
    }

    private static final RowMapper<BackupRun> RUN = (r, i) -> {
        var b = new BackupRun(r.getObject("id", UUID.class), BackupRun.Op.valueOf(r.getString("op")), r.getString("kind"),
                r.getString("zone_slug"));
        b.dir = r.getString("dir");
        b.state = BackupRun.State.valueOf(r.getString("state"));
        b.message = r.getString("message");
        b.volumes = list(r.getString("volumes"));
        b.stopped = list(r.getString("stopped"));
        b.created = list(r.getString("created"));
        b.safetyDir = r.getString("safety_dir");
        b.startedAt = r.getTimestamp("started_at").toInstant();
        b.finishedAt = r.getTimestamp("finished_at") == null ? null : r.getTimestamp("finished_at").toInstant();
        return b;
    };

    public void save(BackupRun b) {
        jdbc.update("""
                insert into backup_run (id, op, kind, zone_slug, dir, state, message, volumes, stopped, created, safety_dir, started_at, finished_at)
                values (?,?,?,?,?,?,?,?,?,?,?,?,?)
                on conflict (id) do update set dir = excluded.dir, state = excluded.state, message = excluded.message,
                volumes = excluded.volumes, stopped = excluded.stopped, created = excluded.created,
                safety_dir = excluded.safety_dir, finished_at = excluded.finished_at""",
                b.id, b.op.name(), b.kind, b.slug, b.dir, b.state.name(), b.message, String.join(" ", b.volumes),
                String.join(" ", b.stopped), String.join(" ", b.created), b.safetyDir, Timestamp.from(b.startedAt),
                b.finishedAt == null ? null : Timestamp.from(b.finishedAt));
    }

    public Optional<BackupRun> find(UUID id) {
        return jdbc.query("select * from backup_run where id = ?", RUN, id).stream().findFirst();
    }

    public List<BackupRun> recent() {
        return jdbc.query("select * from backup_run order by started_at desc limit 30", RUN);
    }

    /** Queued, running, or stuck. */
    public List<BackupRun> open() {
        return jdbc.query("select * from backup_run where state in ('QUEUED','RUNNING','ATTENTION') order by started_at", RUN);
    }

    /** A team's credentials as stored: still encrypted with IGN_SECRET_KEY. */
    public Map<String, String> secrets(String slug) {
        Map<String, String> out = new TreeMap<>();
        jdbc.query("select name, value from zone_secret where zone_slug = ?", r -> {
            out.put(r.getString(1), r.getString(2));
        }, slug);
        return out;
    }

    public void putSecrets(String slug, Map<String, String> encrypted) {
        encrypted.forEach((name, value) -> jdbc.update("insert into zone_secret (zone_slug, name, value) values (?,?,?)"
                + " on conflict (zone_slug, name) do update set value = excluded.value", slug, name, value));
    }

    private static List<String> list(String s) {
        return s == null || s.isBlank() ? List.of() : Arrays.asList(s.split(" "));
    }
}
