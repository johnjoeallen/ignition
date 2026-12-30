package net.dublinux.ignition.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

/** The lines are as runner 13 wrote them. */
class CiFailureTest {

    @Test
    void findsTheFirstRealFailureNotTheAllowedOneOrTheCleanup() {
        var log = new ArrayList<>(List.of(
                "2026-12-30T14:39:56.5615458Z ⭐ Run Main flaky but allowed",
                "2026-12-30T14:39:56.5624562Z allowed-to-fail",
                "⚙️ [runner]: Failed to execute step (but continue-on-error is true): RUN exit status 7",
                "compiling",
                "2026-12-30T14:39:56.5637856Z [ERROR] Tests run: 3, Failures: 1",
                "[ERROR]   ShopTest.total:42 expected 5 but was 4"));
        for (int i = 0; i < 200; i++) {
            log.add("[INFO] noise " + i);
        }
        log.addAll(List.of("⚙️ [runner]: RUN exit status 1", "cleaning", "⚙️ [runner]: RUN exit status 2",
                "🏁  Job failed", "Job 'mixed' failed"));

        String found = CiFailure.of(log).orElseThrow();

        assertThat(found).contains("ShopTest.total:42", "noise 199", "exit status 1", "…")
                .doesNotContain("allowed-to-fail", "continue-on-error", "cleaning", "noise 100\n", "2026-");
    }

    @Test
    void aFailureWithNoCommandIsWhatTheRunnerSays() {
        assertThat(CiFailure.of(List.of("workflow prepared",
                "  ☁️  git clone 'https://data.forgejo.org/actions/nope' # ref=v1",
                "⚙️ [runner]: unable to probe object format: fatal: repository not found",
                "🏁  Job failed")).orElseThrow()).contains("git clone", "repository not found");
    }

    @Test
    void aJobThatDidNotFailHasNone() {
        assertThat(CiFailure.of(List.of("[ERROR] retried", "🏁  Job succeeded"))).isEmpty();
    }
}
