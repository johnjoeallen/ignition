package net.dublinux.ignition.zone;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.Test;

class GitSettingsRolloutTest {

    @Test
    void oneTeamFailingOrSkippedDoesNotStopTheRest() {
        Zone ok = zone("ok");
        Zone broken = zone("broken");
        Zone busy = zone("busy");
        var service = mock(ZoneService.class);
        doThrow(new IllegalStateException("boom")).when(service).applyForgejoSettings(broken);
        var rollout = new GitSettingsRollout(null, service);

        rollout.run(List.of(broken, busy, ok), "busy"::equals);

        verify(service).applyForgejoSettings(ok);
        verify(service, never()).applyForgejoSettings(busy);
        assertThat(rollout.status()).isEqualTo(new GitSettingsRollout.Status(false, 1, 3,
                List.of("broken", "busy (git upgrade running)")));
    }

    private static Zone zone(String slug) {
        var zone = mock(Zone.class);
        when(zone.slug()).thenReturn(slug);
        return zone;
    }
}
