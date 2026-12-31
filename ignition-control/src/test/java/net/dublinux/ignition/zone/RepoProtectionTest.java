package net.dublinux.ignition.zone;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import net.dublinux.ignition.forgejo.ForgejoClient;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class RepoProtectionTest {

    private final ForgejoClient forgejo = mock(ForgejoClient.class);
    private final RepoProtection protection = new RepoProtection(forgejo);

    private static ForgejoClient.Response answer(int status, String body) {
        return new ForgejoClient.Response(status, new ObjectMapper().readTree(body));
    }

    @Test
    void anOldRuleIsTightenedAndTheTagRuleAdded() {
        when(forgejo.get("qb", "/repos/qb/shop/branch_protections/main"))
                .thenReturn(answer(200, "{\"enable_push\":false,\"enable_merge_whitelist\":false}"));
        when(forgejo.get("qb", "/repos/qb/shop/tag_protections")).thenReturn(answer(200, "[]"));
        when(forgejo.patch(anyString(), anyString(), any())).thenReturn(answer(200, "{}"));
        when(forgejo.post(anyString(), anyString(), any())).thenReturn(answer(201, "{}"));

        assertThat(protection.protect("qb", "shop")).isTrue();

        verify(forgejo).patch(eq("qb"), eq("/repos/qb/shop/branch_protections/main"), argThat((Map<String, ?> m) ->
                Boolean.TRUE.equals(m.get("apply_to_admins"))
                        && List.of("ignition-bot").equals(m.get("merge_whitelist_usernames"))));
        verify(forgejo).post("qb", "/repos/qb/shop/tag_protections", Map.of("name_pattern", "v*",
                "whitelist_usernames", List.of("ignition-bot"), "whitelist_teams", List.of()));
    }

    @Test
    void rightRulesAreLeftAlone() {
        when(forgejo.get("qb", "/repos/qb/shop/branch_protections/main")).thenReturn(answer(200,
                "{\"enable_push\":false,\"apply_to_admins\":true,\"enable_merge_whitelist\":true,"
                        + "\"merge_whitelist_usernames\":[\"ignition-bot\"],\"merge_whitelist_teams\":[]}"));
        when(forgejo.get("qb", "/repos/qb/shop/tag_protections")).thenReturn(answer(200,
                "[{\"id\":3,\"name_pattern\":\"v*\",\"whitelist_usernames\":[\"ignition-bot\"],"
                        + "\"whitelist_teams\":[]}]"));

        assertThat(protection.protect("qb", "shop")).isTrue();

        verify(forgejo, never()).post(anyString(), anyString(), any());
        verify(forgejo, never()).patch(anyString(), anyString(), any());
    }

    @Test
    void aRefusalIsReported() {
        when(forgejo.get(anyString(), anyString())).thenReturn(answer(403, "{}"));
        assertThat(protection.protect("qb", "shop")).isFalse();
    }
}
