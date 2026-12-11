package net.dublinux.ignition.zone;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class CiActivityTest {

    private static JsonNode json(String s) {
        return JsonMapper.builder().build().readTree(s);
    }

    /** Shape taken from a real Forgejo 15.0 {@code /actions/runs}: a tag build running, a dispatch and a PR queued. */
    @Test
    void forgejo15RunsBecomeActionsOnTheirOwnRows() {
        List<CiActivity.Action> a = CiActivity.fromRuns(json("""
                {"workflow_runs":[
                  {"id":3,"title":"x","prettyref":"#7","trigger_event":"pull_request","event":"pull_request","status":"waiting","html_url":"http://f/3"},
                  {"id":2,"title":"build","prettyref":"main","trigger_event":"workflow_dispatch","event":"","status":"waiting","html_url":"http://f/2"},
                  {"id":1,"title":"wf","prettyref":"v1.2.3","trigger_event":"push","event":"push","status":"running","html_url":"http://f/1"}
                ],"total_count":3}"""));
        assertThat(a).containsExactly(
                new CiActivity.Action("pr:7", "Running CI for PR #7", "queued", "http://f/3"),
                new CiActivity.Action("dev", "Building main", "queued", "http://f/2"),
                new CiActivity.Action("release", "Building v1.2.3", "running", "http://f/1"));
    }

    @Test
    void finishedParkedAndUnrelatedRunsAreNotActions() {
        assertThat(CiActivity.fromRuns(json("""
                {"workflow_runs":[
                  {"prettyref":"v1.0.0","trigger_event":"push","status":"success"},
                  {"prettyref":"v1.0.1","trigger_event":"push","status":"failure"},
                  {"prettyref":"v1.0.2","trigger_event":"push","status":"cancelled"},
                  {"prettyref":"v1.0.3","trigger_event":"push","status":"skipped"},
                  {"prettyref":"#4","trigger_event":"pull_request","status":"blocked"},
                  {"prettyref":"main","trigger_event":"push","status":"running"},
                  {"prettyref":"nightly","trigger_event":"schedule","status":"running"}
                ]}"""))).isEmpty();
    }

    @Test
    void nothingRunningMeansAnEmptyColumn() {
        assertThat(CiActivity.fromRuns(json("{\"workflow_runs\":[],\"total_count\":0}"))).isEmpty();
        assertThat(CiActivity.fromRuns(json("{}"))).isEmpty();
    }

    /** Forgejo 11 only has {@code /actions/tasks} (runs a runner picked up); a PR's number isn't in it. */
    @Test
    void forgejo11TasksCoverReleaseAndDevButSkipPullRequests() {
        List<CiActivity.Action> a = CiActivity.fromTasks(json("""
                {"workflow_runs":[
                  {"id":1,"event":"push","status":"running","head_branch":"v2.0.0","url":"http://f/1"},
                  {"id":2,"event":"workflow_dispatch","status":"running","head_branch":"main","url":"http://f/2"},
                  {"id":3,"event":"pull_request","status":"running","head_branch":"feat","url":"http://f/3"}
                ],"total_count":3}"""));
        assertThat(a).containsExactly(
                new CiActivity.Action("release", "Building v2.0.0", "running", "http://f/1"),
                new CiActivity.Action("dev", "Building main", "running", "http://f/2"));
    }
}
