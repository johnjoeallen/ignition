package net.dublinux.ignition.zone;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class IssueBranchTest {

    @Test
    void shortTitleIsKeptWhole() {
        assertThat(ZoneService.issueBranch(3, "Get US Mastercard cards")).isEqualTo("3-get-us-mastercard-cards");
    }

    @Test
    void longTitleIsCutToForgejosLimit() {
        assertThat(ZoneService.issueBranch(12, "a".repeat(200))).isEqualTo("12-" + "a".repeat(97));
    }

    @Test
    void cutNameDoesNotEndInAHyphen() {
        // the 100th character is the hyphen between the two words
        assertThat(ZoneService.issueBranch(1, "a".repeat(97) + " tail")).isEqualTo("1-" + "a".repeat(97));
    }
}
