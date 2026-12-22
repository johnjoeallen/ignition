package net.dublinux.ignition.auth;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Which accounts use passkeys, and the rule that follows: an account with a passkey cannot sign in with its password.
 * One passkey is enough for an ordinary user; a platform admin needs two, so losing one device does not leave an admin
 * depending on email alone. The rows are the ones Spring Security's WebAuthn support reads and writes.
 */
@Service
public class PasskeyService {

    public static final int ADMIN_MINIMUM = 2;

    private static final DateTimeFormatter WHEN =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC);

    /** A registered passkey as the account page shows it. The id is the credential id, base64url. */
    public record Passkey(String id, String label, String created, String lastUsed) { }

    private final JdbcTemplate jdbc;

    public PasskeyService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Passkey> list(String email) {
        return jdbc.query("""
                select c.credential_id, c.label, c.created, c.last_used
                  from user_credentials c join user_entities e on e.id = c.user_entity_user_id
                 where lower(e.name) = lower(?) order by c.created nulls first, c.label""",
                (rs, i) -> new Passkey(rs.getString(1), rs.getString(2),
                        when(rs.getTimestamp(3)), when(rs.getTimestamp(4))), email);
    }

    public int count(String email) {
        Integer n = jdbc.queryForObject("""
                select count(*) from user_credentials c join user_entities e on e.id = c.user_entity_user_id
                 where lower(e.name) = lower(?)""", Integer.class, email);
        return n == null ? 0 : n;
    }

    /** Passkeys per account, by lower-case email (accounts with none are absent). */
    public Map<String, Integer> counts() {
        var out = new HashMap<String, Integer>();
        jdbc.query("""
                select lower(e.name), count(*) from user_credentials c
                  join user_entities e on e.id = c.user_entity_user_id group by lower(e.name)""",
                rs -> {
                    out.put(rs.getString(1), rs.getInt(2));
                });
        return out;
    }

    /** Removes one of the account's own passkeys. False if the account has no such passkey. */
    public boolean remove(String email, String credentialId) {
        return jdbc.update("""
                delete from user_credentials where credential_id = ?
                   and user_entity_user_id in (select id from user_entities where lower(name) = lower(?))""",
                credentialId, email) > 0;
    }

    /** Removes every passkey of the account, so it signs in with its password again. */
    public void removeAll(String email) {
        jdbc.update("delete from user_entities where lower(name) = lower(?)", email); // credentials cascade
    }

    /** True when this account may not sign in with its password. */
    public boolean passwordRefused(AppUser u) {
        return count(u.email()) >= (u.isPlatformAdmin() ? ADMIN_MINIMUM : 1);
    }

    private static String when(Timestamp t) {
        Instant i = t == null ? null : t.toInstant();
        return i == null ? "never" : WHEN.format(i);
    }
}
