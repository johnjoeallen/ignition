package net.dublinux.ignition.app;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import net.dublinux.ignition.zone.SecretCipher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * App secrets, kept separately for each environment ({@link SecretScope}). The console lists names and when they changed; a team admin
 * can set, delete and (one at a time, on request, audited) {@link #reveal} a value. {@link #forApp} (decrypted)
 * is for the deploy path. Values are never logged.
 */
@Service
public class AppSecretService {

    static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,63}");
    static final int MAX_VALUE = 8192;
    static final int MAX_SECRETS = 50;

    private final AppSecretRepository repo;
    private final SecretCipher cipher;
    private final JdbcTemplate jdbc;

    public AppSecretService(AppSecretRepository repo, SecretCipher cipher, JdbcTemplate jdbc) {
        this.repo = repo;
        this.cipher = cipher;
        this.jdbc = jdbc;
    }

    /** When this environment's secrets last changed (a save or a delete), if ever. */
    public Optional<Instant> changedAt(String zone, String app, SecretScope scope) {
        return jdbc.query("select changed_at from app_secret_change where zone_slug = ? and app = ? and scope = ?",
                (rs, i) -> rs.getObject(1, OffsetDateTime.class).toInstant(), zone, app, scope.key())
                .stream().findFirst();
    }

    private void markChanged(String zone, String app, SecretScope scope) {
        jdbc.update("insert into app_secret_change (zone_slug, app, scope, changed_at) values (?, ?, ?, now()) "
                + "on conflict (zone_slug, app, scope) do update set changed_at = now()", zone, app, scope.key());
    }

    /** Names and metadata only — no values. */
    public List<AppSecret> list(String zone, String app, SecretScope scope) {
        return repo.findByZoneAndAppAndScopeOrderByName(zone, app, scope.key());
    }

    public void put(String zone, String app, SecretScope scope, String name, String value, String by) {
        if (name == null || !NAME.matcher(name).matches()) {
            throw new IllegalArgumentException("a secret name is letters, digits and _ (not starting with a digit), up to 64");
        }
        if (name.equals("PORT")) {
            throw new IllegalArgumentException("PORT is controlled by the platform");
        }
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException("a secret needs a value");
        }
        if (value.length() > MAX_VALUE) {
            throw new IllegalArgumentException("a secret value is at most " + MAX_VALUE + " characters");
        }
        var key = new AppSecret.Key(zone, app, scope, name);
        var existing = repo.findById(key);
        if (existing.isEmpty() && list(zone, app, scope).size() >= MAX_SECRETS) {
            throw new IllegalArgumentException("at most " + MAX_SECRETS + " secrets per environment");
        }
        String enc = cipher.encrypt(value);
        if (existing.isPresent()) {
            existing.get().set(enc, by);
            repo.save(existing.get());
        } else {
            repo.save(new AppSecret(zone, app, scope, name, enc, by));
        }
        markChanged(zone, app, scope);
    }

    /** One value, decrypted, for a team admin who asked to see it. The caller logs who asked (never the value). */
    public Optional<String> reveal(String zone, String app, SecretScope scope, String name) {
        return repo.findById(new AppSecret.Key(zone, app, scope, name)).map(s -> cipher.decrypt(s.value()));
    }

    public void delete(String zone, String app, SecretScope scope, String name) {
        repo.deleteById(new AppSecret.Key(zone, app, scope, name));
        markChanged(zone, app, scope);
    }

    public void deleteAll(String zone, String app) {
        repo.deleteByZoneAndApp(zone, app);
    }

    /**
     * What a deployment of this environment actually gets: the shared set, then the environment's own on top.
     * Never expose this to a page.
     */
    public Map<String, String> effective(String zone, String app, SecretScope scope) {
        return scope == SecretScope.SHARED ? forApp(zone, app, scope)
                : overlay(forApp(zone, app, SecretScope.SHARED), forApp(zone, app, scope));
    }

    /** The shared set with an environment's own on top: same name, the environment wins. */
    static Map<String, String> overlay(Map<String, String> shared, Map<String, String> own) {
        Map<String, String> out = new LinkedHashMap<>(shared);
        out.putAll(own);
        return out;
    }

    /** When the secrets this environment gets last changed: its own set or the shared one, whichever is later. */
    public Optional<Instant> effectiveChangedAt(String zone, String app, SecretScope scope) {
        Optional<Instant> own = changedAt(zone, app, scope);
        if (scope == SecretScope.SHARED) {
            return own;
        }
        Optional<Instant> shared = changedAt(zone, app, SecretScope.SHARED);
        return own.isPresent() && shared.isPresent() ? Optional.of(own.get().isAfter(shared.get()) ? own.get() : shared.get())
                : own.isPresent() ? own : shared;
    }

    /** Decrypted {@code NAME -> value}, for merging into a deploy. Never expose this to a page. */
    public Map<String, String> forApp(String zone, String app, SecretScope scope) {
        Map<String, String> out = new LinkedHashMap<>();
        for (AppSecret s : list(zone, app, scope)) {
            out.put(s.name(), cipher.decrypt(s.value()));
        }
        return out;
    }
}
