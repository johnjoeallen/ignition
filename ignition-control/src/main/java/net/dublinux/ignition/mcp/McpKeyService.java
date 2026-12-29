package net.dublinux.ignition.mcp;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import net.dublinux.ignition.auth.AppUser;
import net.dublinux.ignition.auth.AppUserRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/** Issues, checks and revokes MCP keys. */
@Service
public class McpKeyService {

    private static final Logger log = LoggerFactory.getLogger(McpKeyService.class);
    private static final SecureRandom RANDOM = new SecureRandom();
    static final String PREFIX = "ign_mcp_";
    public static final int DEFAULT_DAYS = 90;
    public static final int MAX_DAYS = 365;

    private final McpKeyRepository keys;
    private final AppUserRepository users;

    public McpKeyService(McpKeyRepository keys, AppUserRepository users) {
        this.keys = keys;
        this.users = users;
    }

    /** Returns the key itself — the only time it can be seen. */
    public String create(UUID userId, String name, int days) {
        String label = name == null ? "" : name.strip();
        if (label.isEmpty() || label.length() > 80) {
            throw new IllegalArgumentException("give the key a name of 1 to 80 characters");
        }
        if (days < 1 || days > MAX_DAYS) {
            throw new IllegalArgumentException("a key can last 1 to " + MAX_DAYS + " days");
        }
        byte[] b = new byte[32];
        RANDOM.nextBytes(b);
        String key = PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(b);
        keys.save(new McpKey(userId, label, hash(key), key.substring(key.length() - 4),
                Instant.now().plus(Duration.ofDays(days))));
        log.info("MCP key '{}' created for user {}", label, userId);
        return key;
    }

    /** The account a key acts as: empty unless the key is live and the account is active. */
    public Optional<AppUser> authenticate(String key) {
        if (key == null || !key.startsWith(PREFIX)) {
            return Optional.empty();
        }
        Instant now = Instant.now();
        Optional<McpKey> found = keys.findByKeyHash(hash(key)).filter(k -> k.usable(now));
        Optional<AppUser> user = found.flatMap(k -> users.findById(k.getUserId()))
                .filter(u -> u.status() == AppUser.Status.ACTIVE);
        if (user.isPresent()) {
            McpKey k = found.get();
            if (k.getLastUsedAt() == null || k.getLastUsedAt().isBefore(now.minusSeconds(60))) {
                k.used(now);
                keys.save(k);
            }
        }
        return user;
    }

    /** Whose key this is, usable or not — for the record of a refused one. */
    public Optional<String> ownerOf(String key) {
        return keys.findByKeyHash(hash(key)).flatMap(k -> users.findById(k.getUserId())).map(AppUser::email);
    }

    /** A person's keys that have not been revoked, newest first. */
    public List<McpKey> list(UUID userId) {
        return keys.findByUserId(userId).stream().filter(k -> k.getRevokedAt() == null)
                .sorted(Comparator.comparing(McpKey::getCreatedAt).reversed()).toList();
    }

    /** False if that key isn't this person's. */
    public boolean revoke(UUID userId, UUID keyId) {
        Optional<McpKey> key = keys.findById(keyId).filter(k -> k.getUserId().equals(userId));
        key.ifPresent(k -> {
            k.revoke(Instant.now());
            keys.save(k);
        });
        return key.isPresent();
    }

    public void revokeAll(UUID userId) {
        list(userId).forEach(k -> revoke(userId, k.getId()));
    }

    /** Live keys per account, for the Users page. */
    public Map<UUID, Integer> liveCounts() {
        Instant now = Instant.now();
        Map<UUID, Integer> out = new HashMap<>();
        keys.findAll().stream().filter(k -> k.usable(now)).forEach(k -> out.merge(k.getUserId(), 1, Integer::sum));
        return out;
    }

    static String hash(String key) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(key.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
