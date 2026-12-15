package net.dublinux.ignition.mirror;

import java.time.LocalDate;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

class GithubProbeTest {

    static final ObjectMapper J = new ObjectMapper();

    @Test
    void statusDecidesNotWording() {
        assertThat(GithubProbe.decide(401, null, "", J)).isEqualTo(MirrorState.CREDENTIALS_INVALID);
        assertThat(GithubProbe.decide(404, null, "", J)).isEqualTo(MirrorState.TARGET_MISSING);
        assertThat(GithubProbe.decide(403, "12", "", J)).isEqualTo(MirrorState.NO_WRITE_ACCESS);
        assertThat(GithubProbe.decide(403, "0", "", J)).isNull();          // rate limited: says nothing about the token
        assertThat(GithubProbe.decide(500, null, "", J)).isNull();
    }

    @Test
    void validTokenWithoutPushRightsIsNoWriteAccess() {
        assertThat(GithubProbe.decide(200, "50", "{\"permissions\":{\"push\":false}}", J)).isEqualTo(MirrorState.NO_WRITE_ACCESS);
        assertThat(GithubProbe.decide(200, "50", "{\"permissions\":{\"push\":true}}", J)).isNull();
    }

    @Test
    void readsGithubsTokenExpiryHeader() {
        assertThat(GithubProbe.expiry("2026-03-01 12:00:00 UTC")).isEqualTo(LocalDate.of(2026, 3, 1));
        assertThat(GithubProbe.expiry(null)).isNull();
        assertThat(GithubProbe.expiry("soon")).isNull();
    }
}
