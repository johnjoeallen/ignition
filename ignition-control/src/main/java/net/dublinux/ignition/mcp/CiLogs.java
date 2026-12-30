package net.dublinux.ignition.mcp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import net.dublinux.ignition.forgejo.ForgejoClient;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * An app's CI runs and what their jobs printed. Forgejo's API has no job logs, so they come from the download link
 * of its web UI, in a session signed in as the team's bot. The caller must already have checked that the person
 * may see the app.
 */
@Component
public class CiLogs {

    private static final int MAX_JOBS = 20;
    private static final int MAX_ATTEMPTS = 10;
    private static final int SEARCHED = 20_000;
    private static final int DEFAULT_LINES = 100;
    private static final Pattern JOB = Pattern.compile("received task \\d+ of job (.+?), triggered by");

    private final ForgejoClient forgejo;

    public CiLogs(ForgejoClient forgejo) {
        this.forgejo = forgejo;
    }

    /** The latest runs, newest first. A job no runner has picked up yet is not listed. */
    List<Map<String, Object>> runs(String team, String app) {
        var runs = new LinkedHashMap<Integer, Map<String, Object>>();
        for (JsonNode t : tasks(team, app)) {
            var run = runs.computeIfAbsent(t.path("run_number").asInt(), n -> {
                var r = new LinkedHashMap<String, Object>();
                r.put("run", n);
                r.put("workflow", t.path("workflow_id").asString(""));
                r.put("title", t.path("display_title").asString(""));
                r.put("event", t.path("event").asString(""));
                r.put("branch", t.path("head_branch").asString(""));
                r.put("commit", t.path("head_sha").asString(""));
                r.put("started", t.path("run_started_at").asString(""));
                r.put("jobs", new ArrayList<Map<String, String>>());
                return r;
            });
            @SuppressWarnings("unchecked")
            var jobs = (List<Map<String, String>>) run.get("jobs");
            jobs.add(Map.of("job", t.path("name").asString(""), "status", t.path("status").asString("")));
        }
        return runs.values().stream().limit(10).toList();
    }

    /**
     * For each job of a run, from its latest attempt: why it failed, if it did. {@code lines} is how much of the end
     * of each log to add, 0 for none; a run in which nothing failed gets the last 100 lines anyway.
     */
    List<Map<String, Object>> logs(String team, String app, int run, int lines) {
        var session = forgejo.webSignIn(team).orElseThrow(
                () -> new McpTools.ToolError("git can't be asked for logs right now"));
        String base = "/%s/%s/actions/runs/%d/jobs/".formatted(team, app, run);
        List<Map<String, Object>> out = new ArrayList<>();
        var seen = new java.util.HashSet<String>();
        List<ForgejoClient.Log> read = new ArrayList<>();
        for (int job = 0; job < MAX_JOBS; job++) {
            var log = latest(session, base + job, SEARCHED);
            if (log == null) {
                continue; // skipped or not started
            }
            // Forgejo answers a job number past the last with the first job again
            if (!seen.add(log.first())) {
                break;
            }
            Matcher name = JOB.matcher(log.first());
            var entry = new LinkedHashMap<String, Object>();
            entry.put("job", name.find() ? name.group(1) : "job " + (job + 1));
            var failure = CiFailure.of(log.lines());
            entry.put("failed", failure.isPresent());
            failure.ifPresent(f -> entry.put("failure", f));
            out.add(entry);
            read.add(log);
        }
        if (out.isEmpty()) {
            throw new McpTools.ToolError("no logs for run " + run + " — list the runs by leaving out run");
        }
        boolean failed = out.stream().anyMatch(j -> (boolean) j.get("failed"));
        int wanted = lines > 0 || failed ? lines : DEFAULT_LINES;
        for (int i = 0; wanted > 0 && i < out.size(); i++) {
            var log = read.get(i);
            var end = log.lines().subList(Math.max(0, log.lines().size() - wanted), log.lines().size());
            out.get(i).put("earlier_lines_left_out", log.total() - end.size());
            out.get(i).put("log", end.stream().map(CiFailure::withoutTime)
                    .collect(java.util.stream.Collectors.joining("\n")));
        }
        return out;
    }

    private static ForgejoClient.Log latest(ForgejoClient.WebSession session, String job, int lines) {
        var log = session.log(job + "/attempt/1/logs", lines);
        if (log == null) {
            return session.log(job + "/logs", lines); // Forgejo 11 has no attempts in the address
        }
        for (int attempt = 2; attempt <= MAX_ATTEMPTS; attempt++) {
            var next = session.log(job + "/attempt/" + attempt + "/logs", lines);
            if (next == null) {
                break;
            }
            log = next;
        }
        return log;
    }

    private JsonNode tasks(String team, String app) {
        var res = forgejo.get(team, "/repos/%s/%s/actions/tasks?limit=50".formatted(team, app));
        if (!res.ok() || res.body() == null) {
            throw new McpTools.ToolError("git can't be asked about CI right now");
        }
        return res.body().path("workflow_runs");
    }
}
