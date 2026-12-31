package net.dublinux.ignition.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;

import net.dublinux.ignition.app.AppSecret;
import net.dublinux.ignition.app.AppSecretService;
import net.dublinux.ignition.app.SecretScope;
import net.dublinux.ignition.auth.AppUser;
import net.dublinux.ignition.auth.ZoneAccessService;
import net.dublinux.ignition.auth.ZoneMember;
import net.dublinux.ignition.forgejo.ForgejoClient;
import net.dublinux.ignition.move.MoveLock;
import net.dublinux.ignition.release.ReleaseService;
import net.dublinux.ignition.zone.ZoneRepository;
import net.dublinux.ignition.zone.ZoneService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class McpToolsTest {

    private final JsonMapper json = JsonMapper.builder().build();
    private final AppUser alice = new AppUser("alice@example.com", AppUser.Status.ACTIVE, true, true);
    private final ForgejoClient forgejo = mock(ForgejoClient.class);
    private final ZoneService zoneService = mock(ZoneService.class);
    private final UserActivity activity = mock(UserActivity.class);
    private String checks = "{\"state\":\"\",\"statuses\":[]}";
    private McpTools tools;
    private int ahead;
    private String mainCommit = "moved";

    private ZoneAccessService access;
    private final AppSecretService secrets = mock(AppSecretService.class);

    @BeforeEach
    void setUp() {
        access = mock(ZoneAccessService.class);
        when(access.zonesFor(alice.id())).thenReturn(List.of(new ZoneAccessService.MyZone("qb", ZoneMember.Role.MEMBER)));
        when(forgejo.get(anyString(), anyString())).thenAnswer(i -> {
            String path = i.getArgument(1);
            String body = path.endsWith("/issues/1") ? "{\"title\":\"Fix it\",\"state\":\"open\"}"
                    : path.contains("/pulls?") ? "[{\"number\":2,\"head\":{\"ref\":\"1-fix-it\"},\"base\":{\"ref\":\"main\"}}]"
                    : path.endsWith("/pulls/2") ? "{\"mergeable\":true,\"merge_base\":\"a\",\"head\":{\"sha\":\"b\"}}"
                    : path.endsWith("/branches/main") ? "{\"commit\":{\"id\":\"" + mainCommit + "\"}}"
                    : path.endsWith("/status") ? checks
                    : path.endsWith("/reviews") ? "[]"
                    : path.contains("/compare/") ? "{\"total_commits\":" + ahead + "}" : "{}";
            return new ForgejoClient.Response(200, json.readTree(body));
        });
        when(forgejo.postAsUser(anyString(), anyString(), any(), anyString()))
                .thenReturn(new ForgejoClient.Response(200, json.readTree("{}")));
        when(forgejo.post(anyString(), anyString(), any()))
                .thenReturn(new ForgejoClient.Response(200, null));
        when(zoneService.gitUsername("qb", alice.email())).thenReturn("alice");
        when(forgejo.patchAsUser(anyString(), anyString(), any(), anyString()))
                .thenReturn(new ForgejoClient.Response(201, json.readTree("{}")));
        when(forgejo.deleteAsUser(anyString(), anyString(), anyString()))
                .thenReturn(new ForgejoClient.Response(204, null));
        when(zoneService.myPat("qb", alice.email(), alice.id())).thenReturn("pat");
        when(zoneService.branchFor("qb", "shop", 1, "Fix it")).thenReturn("1-fix-it");
        tools = new McpTools(zoneService, mock(ZoneRepository.class), access, forgejo, MoveLock.none(), activity, new CiLogs(forgejo), secrets);
    }

    private Object call(String tool, String args) {
        return tools.call(alice, tool, json.readTree(args));
    }

    @Test
    void onlyATeamAdminSetsSecretsAndNoValueMeansADummyThatNeverReplacesARealOne() {
        String args = "{\"team\":\"qb\",\"app\":\"shop\",\"name\":\"API_KEY\"}";
        // alice is a platform admin, who may; bob is a plain member of the team, who may not until made its admin
        var bob = new AppUser("bob@example.com", AppUser.Status.ACTIVE, false, true);
        when(access.zonesFor(bob.id()))
                .thenReturn(List.of(new ZoneAccessService.MyZone("qb", ZoneMember.Role.MEMBER)));
        when(zoneService.myPat("qb", bob.email(), bob.id())).thenReturn("pat");
        java.util.function.Function<String, Object> set = a -> tools.call(bob, "set_secret", json.readTree(a));
        assertThatThrownBy(() -> set.apply(args)).hasMessageContaining("team admin");
        org.mockito.Mockito.verifyNoInteractions(secrets);

        when(access.zonesFor(bob.id()))
                .thenReturn(List.of(new ZoneAccessService.MyZone("qb", ZoneMember.Role.ZONE_ADMIN)));
        var made = set.apply(args);
        var value = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.Mockito.verify(secrets).put(org.mockito.ArgumentMatchers.eq("qb"),
                org.mockito.ArgumentMatchers.eq("shop"), org.mockito.ArgumentMatchers.eq(SecretScope.SHARED),
                org.mockito.ArgumentMatchers.eq("API_KEY"), value.capture(),
                org.mockito.ArgumentMatchers.eq(bob.email()));
        assertThat(value.getValue()).startsWith("dummy-").hasSizeGreaterThan(20);
        assertThat(made.toString()).contains("created").doesNotContain(value.getValue());

        var existing = mock(AppSecret.class);
        when(existing.name()).thenReturn("API_KEY");
        when(secrets.list("qb", "shop", SecretScope.SHARED)).thenReturn(List.of(existing));
        org.mockito.Mockito.clearInvocations(secrets);
        assertThat(set.apply(args).toString()).contains("unchanged");
        org.mockito.Mockito.verify(secrets, org.mockito.Mockito.never()).put(any(), any(), any(), any(), any(), any());

        assertThat(set.apply(args.replace("}", ",\"value\":\"s3cret\"}")).toString())
                .contains("updated").doesNotContain("s3cret");
        org.mockito.Mockito.verify(secrets).put("qb", "shop", SecretScope.SHARED, "API_KEY", "s3cret", bob.email());
    }

    @Test
    void releaseTagsOnlyTheCommitThatWasShownAndOnlyNewWork() {
        when(zoneService.pendingRelease("qb", "shop")).thenReturn(
                new ReleaseService.Pending(true, "v0.3.1", null, 2, List.of(), "patch"));
        when(zoneService.releaseFor("qb", "shop", "patch", "abc", alice.email()))
                .thenReturn(new ReleaseService.Result(201, "", "v0.3.2", "patch"));
        String args = "{\"team\":\"qb\",\"app\":\"shop\",\"bump\":\"fix\",\"commit\":\"abc\"}";
        assertThatThrownBy(() -> call("release", args)).hasMessageContaining("main has moved");

        mainCommit = "abc";
        assertThat(json.writeValueAsString(call("release", args))).contains("v0.3.2");

        when(zoneService.pendingRelease("qb", "shop")).thenReturn(
                new ReleaseService.Pending(true, "v0.3.2", null, 0, List.of(), "patch"));
        assertThatThrownBy(() -> call("release", args)).hasMessageContaining("nothing");
        verify(zoneService).releaseFor("qb", "shop", "patch", "abc", alice.email());
    }

    @Test
    void anAppIsCreatedOnlyUnderAFreeName() {
        var made = new ForgejoClient.Response(201, json.readTree("{\"clone_url\":\"https://git/qb/my-app.git\"}"));
        when(zoneService.createApp("qb", "my-app", "", "My App")).thenReturn(made);
        String args = "{\"team\":\"qb\",\"name\":\" My App \"}";
        // the stubbed git answers 200 for any repo, so the name is taken
        assertThatThrownBy(() -> call("create_app", args)).hasMessageContaining("already has an app");
        verify(zoneService, never()).createApp(anyString(), anyString(), anyString(), anyString());

        when(forgejo.get("qb", "/repos/qb/my-app")).thenReturn(new ForgejoClient.Response(404, null));
        assertThat(json.writeValueAsString(call("create_app", args))).contains("https://git/qb/my-app.git");

        assertThatThrownBy(() -> call("create_app", "{\"team\":\"qb\",\"name\":\"!!\"}"))
                .hasMessageContaining("letter or digit");
    }

    @Test
    void ciLogsStopWhereForgejoRepeatsTheFirstJob() {
        var first = new ForgejoClient.Log("x received task 3 of job build, triggered by event: push", List.of("boom"), 40);
        var second = new ForgejoClient.Log("x received task 4 of job deploy, triggered by event: push", List.of("ok"), 1);
        // as Forgejo 15: attempts in the address, and a job number past the last answers with the first
        ForgejoClient.WebSession session = (path, max) -> !path.endsWith("/attempt/1/logs") ? null
                : path.contains("/jobs/1/") ? second : first;
        when(forgejo.webSignIn("qb")).thenReturn(java.util.Optional.of(session));

        String out = json.writeValueAsString(call("ci_logs", "{\"team\":\"qb\",\"app\":\"shop\",\"run\":7}"));

        assertThat(out).contains("\"build\"", "\"deploy\"", "boom", "\"failed\":false", "\"earlier_lines_left_out\":39");
        assertThat(out.split("boom", -1)).hasSize(2);
    }

    @Test
    void anAppDescriptionCanBeChangedOrClearedButNotOmitted() {
        when(zoneService.updateRepoDescription(anyString(), anyString(), anyString()))
                .thenReturn(new ForgejoClient.Response(200, null));
        call("set_app_description", "{\"team\":\"qb\",\"app\":\"shop\",\"description\":\" A shop \"}");
        verify(zoneService).updateRepoDescription("qb", "shop", "A shop");
        call("set_app_description", "{\"team\":\"qb\",\"app\":\"shop\",\"description\":\"\"}");
        verify(zoneService).updateRepoDescription("qb", "shop", "");
        assertThatThrownBy(() -> call("set_app_description", "{\"team\":\"qb\",\"app\":\"shop\"}"))
                .hasMessageContaining("missing argument");
    }

    @Test
    void aPlatformAdminStillOnlyReachesTheirOwnTeams() {
        assertThatThrownBy(() -> call("list_apps", "{\"team\":\"other\"}")).hasMessageContaining("not a member");
        verifyNoInteractions(forgejo);
    }

    @Test
    void everyTeamToolRefusesSomeoneWhoIsNotAMember() {
        for (var tool : McpTools.TOOLS) {
            if (tool.params().stream().anyMatch(p -> p.name().equals("team"))) {
                assertThatThrownBy(() -> call(tool.name(), "{\"team\":\"other\",\"app\":\"shop\",\"number\":1}"))
                        .as(tool.name()).hasMessageContaining("not a member");
            }
        }
        verifyNoInteractions(forgejo, zoneService);
    }

    @Test
    void anAppNamedInAnotherCaseIsActedOnByItsRealName() {
        when(forgejo.get("qb", "/repos/qb/SHOP"))
                .thenReturn(new ForgejoClient.Response(200, json.readTree("{\"name\":\"shop\"}")));
        when(zoneService.updateRepoDescription(anyString(), anyString(), anyString()))
                .thenReturn(new ForgejoClient.Response(200, null));
        call("set_app_description", "{\"team\":\"qb\",\"app\":\"SHOP\",\"description\":\"x\"}");
        verify(zoneService).updateRepoDescription("qb", "shop", "x");
    }

    @Test
    void anAppNameCannotWalkTheForgejoApi() {
        for (String name : List.of("..", "../../admin/users", "a/b", "x?y")) {
            assertThatThrownBy(() -> call("list_issues", "{\"team\":\"qb\",\"app\":\"" + name + "\"}"))
                    .hasMessageContaining("has no app");
        }
        verifyNoInteractions(forgejo);
    }

    @Test
    void mergeSquashesTheCheckedCommitAsTheBot() {
        call("merge_pr", "{\"team\":\"qb\",\"app\":\"shop\",\"number\":1}");

        verify(forgejo).post("qb", "/repos/qb/shop/pulls/2/merge", java.util.Map.of("Do", "squash",
                "head_commit_id", "b", "delete_branch_after_merge", true, "MergeMessageField", "Merged by alice"));
    }

    @Test
    void aFailedCheckStopsTheMerge() {
        checks = "{\"state\":\"failure\",\"statuses\":[{}]}";

        assertThatThrownBy(() -> call("merge_pr", "{\"team\":\"qb\",\"app\":\"shop\",\"number\":1}"))
                .hasMessageContaining("checks are failure");
        verify(forgejo, never()).post(anyString(), anyString(), any());
    }

    @Test
    void withoutTheirOwnGitTokenNothingIsWritten() {
        when(zoneService.myPat("qb", alice.email(), alice.id())).thenReturn(null);

        assertThatThrownBy(() -> call("merge_pr", "{\"team\":\"qb\",\"app\":\"shop\",\"number\":1}"))
                .hasMessageContaining("no git token");
        verify(forgejo, never()).post(anyString(), anyString(), any());
    }

    @Test
    void closingAnIssueClosesItsPullRequestAndDeletesItsBranch() {
        call("close", "{\"team\":\"qb\",\"app\":\"shop\",\"number\":1}");

        var order = inOrder(forgejo);
        order.verify(forgejo).patchAsUser("qb", "/repos/qb/shop/pulls/2", Map.of("state", "closed"), "pat");
        order.verify(forgejo).patchAsUser("qb", "/repos/qb/shop/issues/1", Map.of("state", "closed"), "pat");
        order.verify(forgejo).deleteAsUser("qb", "/repos/qb/shop/branches/1-fix-it", "pat");
    }

    @Test
    void closingByBranchFindsItsIssue() {
        call("close", "{\"team\":\"qb\",\"app\":\"shop\",\"branch\":\"1-fix-it\"}");

        verify(forgejo).patchAsUser("qb", "/repos/qb/shop/issues/1", Map.of("state", "closed"), "pat");
        verify(forgejo).deleteAsUser("qb", "/repos/qb/shop/branches/1-fix-it", "pat");
    }

    @Test
    void unmergedCommitsAreOnlyDiscardedWhenAgreed() {
        ahead = 2;

        assertThatThrownBy(() -> call("close", "{\"team\":\"qb\",\"app\":\"shop\",\"number\":1}"))
                .hasMessageContaining("2 commit(s)");
        verify(forgejo, never()).patchAsUser(anyString(), anyString(), any(), anyString());
        verify(forgejo, never()).deleteAsUser(anyString(), anyString(), anyString());

        call("close", "{\"team\":\"qb\",\"app\":\"shop\",\"number\":1,\"discard_unmerged\":true}");
        verify(forgejo).deleteAsUser("qb", "/repos/qb/shop/branches/1-fix-it", "pat");
    }

    @Test
    void theBranchCanBeKept() {
        ahead = 2;

        call("close", "{\"team\":\"qb\",\"app\":\"shop\",\"number\":1,\"keep_branch\":true}");

        verify(forgejo).patchAsUser("qb", "/repos/qb/shop/pulls/2", Map.of("state", "closed"), "pat");
        verify(forgejo).patchAsUser("qb", "/repos/qb/shop/issues/1", Map.of("state", "closed"), "pat");
        verify(forgejo, never()).deleteAsUser(anyString(), anyString(), anyString());
    }

    @Test
    void mainAndOddBranchNamesAreNeverDeleted() {
        for (String name : List.of("main", "../x", "a?b", "a/../b")) {
            assertThatThrownBy(() -> call("close",
                    "{\"team\":\"qb\",\"app\":\"shop\",\"branch\":\"" + name + "\"}"))
                    .isInstanceOf(McpTools.ToolError.class);
        }
        verify(forgejo, never()).deleteAsUser(anyString(), anyString(), anyString());
    }

    @Test
    void userActivityIsForPlatformAdminsOnly() {
        // alice is a platform admin, bob is not
        var bob = new AppUser("bob@example.com", AppUser.Status.ACTIVE, false, true);
        assertThatThrownBy(() -> tools.call(bob, "user_activity", json.readTree("{\"email\":\"x@example.com\"}")))
                .hasMessageContaining("only a platform admin");
        verifyNoInteractions(activity);
        assertThat(McpTools.toolsFor(bob)).extracting(McpTools.Tool::name).doesNotContain("user_activity");
        assertThat(McpTools.toolsFor(alice)).extracting(McpTools.Tool::name).contains("user_activity");

        call("user_activity", "{\"email\":\"x@example.com\",\"days\":9000}");
        verify(activity).of("x@example.com", 365);
    }

    @Test
    void theLatestSkillsAndWorkflowsCanBePulled() {
        assertThat(json.writeValueAsString(call("latest_skills", "{}")))
                .contains(".claude/skills/ignition-workflow/SKILL.md").contains("# Ignition workflow");
        assertThat(json.writeValueAsString(call("latest_workflows", "{}")))
                .contains(".forgejo/workflows/deploy.yml").contains(".forgejo/workflows/pr-preview.yml");
        assertThat(json.writeValueAsString(call("help", "{}"))).contains("__update_skills");
    }
}
