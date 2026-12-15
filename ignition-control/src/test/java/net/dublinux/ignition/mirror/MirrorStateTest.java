package net.dublinux.ignition.mirror;

import java.time.LocalDate;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class MirrorStateTest {

    @Test
    void forgejoCredentialErrorIsAnInvalidOrExpiredToken() {
        // Observed on Forgejo 15.0.12 with a wrong token
        assertThat(MirrorState.classify("push failed: remote: Credentials are incorrect or have expired. Retry"))
                .isEqualTo(MirrorState.CREDENTIALS_INVALID);
        assertThat(MirrorState.classify("remote: Invalid username or token. Password authentication is not supported"))
                .isEqualTo(MirrorState.CREDENTIALS_INVALID);
        assertThat(MirrorState.classify("fatal: Authentication failed for 'https://github.com/o/r.git/'"))
                .isEqualTo(MirrorState.CREDENTIALS_INVALID);
        assertThat(MirrorState.CREDENTIALS_INVALID.problem()).isTrue();
        assertThat(MirrorState.CREDENTIALS_INVALID.tokenProblem()).isTrue();
    }

    @Test
    void otherFailuresAreToldApart() {
        assertThat(MirrorState.classify("remote: Permission to o/r.git denied to someone."))
                .isEqualTo(MirrorState.NO_WRITE_ACCESS);
        assertThat(MirrorState.classify("remote: Repository not found.")).isEqualTo(MirrorState.TARGET_MISSING);
        assertThat(MirrorState.classify("something odd")).isEqualTo(MirrorState.FAILED);
        assertThat(MirrorState.classify("")).isEqualTo(MirrorState.OK);
        assertThat(MirrorState.classify(null)).isEqualTo(MirrorState.OK);
    }

    @Test
    void collisionIsNotReportedAsAFailure() {
        assertThat(MirrorState.transientCollision("! [remote rejected] main -> main (reference already exists)")).isTrue();
        assertThat(MirrorState.transientCollision("Authentication failed")).isFalse();
    }

    @Test
    void tokenExpiryFromRecordedDate() {
        LocalDate today = LocalDate.of(2026, 12, 15);
        assertThat(MirrorService.tokenStateOf(true, LocalDate.of(2026, 12, 14), today)).isEqualTo(MirrorState.TOKEN_EXPIRED);
        assertThat(MirrorService.tokenStateOf(true, today, today)).isEqualTo(MirrorState.OK);
        assertThat(MirrorService.tokenStateOf(true, null, today)).isEqualTo(MirrorState.OK);
        assertThat(MirrorService.tokenStateOf(false, null, today)).isEqualTo(MirrorState.BLOCKED);
    }

    @Test
    void targetsAreNormalised() {
        assertThat(MirrorService.normalizeTarget("https://github.com/acme/up-periscope.git")).isEqualTo("acme/up-periscope");
        assertThat(MirrorService.normalizeTarget(" acme/up-periscope/ ")).isEqualTo("acme/up-periscope");
    }
}
