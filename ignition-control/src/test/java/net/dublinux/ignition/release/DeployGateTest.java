package net.dublinux.ignition.release;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Optional;

import net.dublinux.ignition.forgejo.ForgejoClient;
import net.dublinux.ignition.zone.Zone;
import net.dublinux.ignition.zone.ZoneRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

class DeployGateTest {

    private final ForgejoClient forgejo = mock(ForgejoClient.class);
    private final ZoneRepository zones = mock(ZoneRepository.class);
    private final DeployGate gate = new DeployGate(forgejo, zones);
    private static final String IMAGE = "git.qb.example/qb/shop:v1.2.0";

    @BeforeEach
    void aReleaseExists() {
        Zone zone = mock(Zone.class);
        when(zone.gitHost()).thenReturn("git.qb.example");
        when(zones.find("qb")).thenReturn(Optional.of(zone));
        var missing = new ForgejoClient.Response(404, null);
        when(forgejo.get(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(missing);
        when(forgejo.get("qb", "/repos/qb/shop/tags/v1.2.0")).thenReturn(new ForgejoClient.Response(200,
                new ObjectMapper().readTree("{\"commit\":{\"sha\":\"abc\"}}")));
    }

    @Test
    void theTaggedCommitAndItsImageAreAllowed() {
        assertThat(gate.refusal("qb", "shop", "shop", IMAGE, "abc")).isNull();
    }

    @Test
    void anythingElseIsRefused() {
        assertThat(gate.refusal("qb", "shop", "shop", IMAGE, "def")).contains("not the commit");
        assertThat(gate.refusal("qb", "shop", "shop", IMAGE, "main")).contains("not the commit");
        assertThat(gate.refusal("qb", "shop", "shop", "git.qb.example/qb/shop:v9.0.0", "abc")).contains("no release");
        assertThat(gate.refusal("qb", "shop", "shop", "git.qb.example/qb/shop:my-branch", "abc")).isNotNull();
        assertThat(gate.refusal("qb", "shop", "shop", "git.qb.example/qb/other:v1.2.0", "abc")).isNotNull();
        assertThat(gate.refusal("qb", "shop", "other", IMAGE, "abc")).contains("preview");
    }

    @Test
    void aPreviewMayNotTakeOverAnAppWithItsOwnRepo() {
        assertThat(gate.refusal("qb", "shop-pr-4", "shop", "git.qb.example/qb/shop:pr-4", "abc")).isNull();
        when(forgejo.get("qb", "/repos/qb/shop-pr-4")).thenReturn(new ForgejoClient.Response(200, null));
        assertThat(gate.refusal("qb", "shop-pr-4", "shop", "git.qb.example/qb/shop:pr-4", "abc")).isNotNull();
    }
}
