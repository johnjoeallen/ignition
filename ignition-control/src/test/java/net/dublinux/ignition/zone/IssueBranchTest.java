package net.dublinux.ignition.zone;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Map;

import net.dublinux.ignition.config.IgnitionProperties;
import net.dublinux.ignition.forgejo.ForgejoClient;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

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

    @Test
    void anIssueWithNoBranchIsGivenOne() {
        var json = JsonMapper.builder().build();
        var forgejo = mock(ForgejoClient.class);
        when(forgejo.get(anyString(), anyString())).thenAnswer(i -> {
            String path = i.getArgument(1);
            String body = path.startsWith("/orgs/")
                    ? "[{\"name\":\"web\",\"open_issues_count\":2},{\"name\":\"quiet\",\"open_issues_count\":0}]"
                    : path.contains("/issues?")
                    ? "[{\"number\":1,\"title\":\"Has one\"},{\"number\":2,\"title\":\"Needs one\"}]"
                    : "[{\"name\":\"main\"},{\"name\":\"1-has-one\"}]";
            return new ForgejoClient.Response(200, json.readTree(body));
        });
        when(forgejo.post(anyString(), anyString(), any()))
                .thenReturn(new ForgejoClient.Response(201, json.readTree("{}")));
        var service = new ZoneService(null, null, null, null, forgejo, null, null, null, null, null,
                new IgnitionProperties(), null);

        service.createMissingIssueBranches("qb");

        verify(forgejo).post("qb", "/repos/qb/web/branches",
                Map.of("new_branch_name", "2-needs-one", "old_branch_name", "main"));
        verify(forgejo).post(anyString(), anyString(), any());
        verify(forgejo, never()).get(eq("qb"), eq("/repos/qb/quiet/issues?type=issues&state=open&limit=50"));
    }

    @Test
    void aRetitledIssueKeepsItsBranch() {
        var json = JsonMapper.builder().build();
        var forgejo = mock(ForgejoClient.class);
        when(forgejo.get(anyString(), anyString())).thenAnswer(i -> {
            String path = i.getArgument(1);
            String body = path.contains("/issues?")
                    ? "[{\"number\":1,\"title\":\"New title\"}]"
                    : "[{\"name\":\"main\"},{\"name\":\"11-other\"},{\"name\":\"1-old-title\"}]";
            return new ForgejoClient.Response(200, json.readTree(body));
        });
        var service = new ZoneService(null, null, null, null, forgejo, null, null, null, null, null,
                new IgnitionProperties(), null);

        assertThat(service.issues("qb", "web")).extracting(ZoneService.IssueView::branchName)
                .containsExactly("1-old-title");
        verify(forgejo, never()).post(anyString(), anyString(), any());
    }
}
