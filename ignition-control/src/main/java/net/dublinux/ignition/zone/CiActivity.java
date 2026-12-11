package net.dublinux.ignition.zone;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * What a repo's CI is doing right now, read from Forgejo's Actions API: the "actions" column of the
 * repo page's Deployments table. Only runs that are queued or running are returned — a finished run
 * is not an action, so the column empties itself the moment nothing is in flight.
 */
public final class CiActivity {

    private CiActivity() {}

    /**
     * One thing CI is doing. {@code target} says which Deployments row it belongs to:
     * {@code release}, {@code dev} or {@code pr:<number>}; {@code state} is {@code queued} or {@code running}.
     */
    public record Action(String target, String label, String state, String url) {}

    private static final Pattern RELEASE_TAG = Pattern.compile("v\\d+\\.\\d+\\.\\d+");
    private static final Pattern PR_REF = Pattern.compile("#(\\d+)");

    /**
     * Parses {@code GET /repos/{o}/{r}/actions/runs} (Forgejo 15: lists queued and running runs, with
     * {@code prettyref} = the tag, branch or {@code #<pr>}, and {@code trigger_event}).
     */
    public static List<Action> fromRuns(JsonNode body) {
        List<Action> out = new ArrayList<>();
        for (JsonNode run : body.path("workflow_runs")) {
            String state = state(run.path("status").asText(""));
            if (state == null) continue;
            String event = run.path("trigger_event").asText(run.path("event").asText(""));
            add(out, event, run.path("prettyref").asText(""), state, run.path("html_url").asText(""));
        }
        return out;
    }

    /**
     * Parses {@code GET /repos/{o}/{r}/actions/tasks} (Forgejo 11, which has no runs listing): only runs a
     * runner has already picked up, so a queued run isn't visible there, and a pull request's number isn't
     * given — those are skipped rather than guessed.
     */
    public static List<Action> fromTasks(JsonNode body) {
        List<Action> out = new ArrayList<>();
        for (JsonNode task : body.path("workflow_runs")) {
            String state = state(task.path("status").asText(""));
            if (state == null) continue;
            add(out, task.path("event").asText(""), task.path("head_branch").asText(""), state,
                    task.path("url").asText(""));
        }
        return out;
    }

    /** {@code running} / {@code queued} for a run that is in flight, null for anything finished or parked. */
    private static String state(String status) {
        return switch (status) {
            case "running" -> "running";
            case "waiting", "queued", "pending" -> "queued";
            default -> null;           // success, failure, cancelled, skipped, and blocked (needs approval)
        };
    }

    private static void add(List<Action> out, String event, String ref, String state, String url) {
        switch (event) {
            case "push" -> {
                if (RELEASE_TAG.matcher(ref).matches()) {
                    out.add(new Action("release", "Building " + ref, state, url));
                }
            }
            case "workflow_dispatch" -> out.add(new Action("dev", "Building main", state, url));
            case "pull_request" -> {
                Matcher m = PR_REF.matcher(ref);
                if (m.matches()) {
                    out.add(new Action("pr:" + m.group(1), "Running CI for PR #" + m.group(1), state, url));
                }
            }
            default -> { }
        }
    }
}
