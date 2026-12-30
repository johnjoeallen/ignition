package net.dublinux.ignition.mcp;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Picks the part of a failed job's log that says why it failed. The end of the log is often cleanup or a tool's help
 * text, so this works from the runner's first report of a failure: the lines of that step which look like errors,
 * and the last lines before the report. The runner does not always print a step's heading, so nothing relies on one.
 */
final class CiFailure {

    private CiFailure() {}

    private static final Pattern TIMESTAMP = Pattern.compile("^\\d{4}-\\d\\d-\\d\\dT[\\d:.]+Z ");
    /** A step that really failed; one allowed to fail (continue-on-error) is worded differently. */
    private static final Pattern STEP_FAILED = Pattern.compile("\\[runner]: RUN exit status|❌\\s+Failure - |exitcode '\\d+': failure");
    private static final Pattern JOB_FAILED = Pattern.compile("🏁\\s+Job failed");
    private static final Pattern STEP_START = Pattern.compile("⭐ Run |\\[runner]:|workflow prepared|✅\\s+Success - ");
    private static final Pattern ERROR = Pattern.compile("(?i)\\[error]|\\berror\\b\\s*[:\\[]|^\\s*error\\b|npm err!"
            + "|\\bfail(ed|ure)?\\b|\\b(failures|errors): [1-9]|exception\\b|\\bfatal\\b|denied|unauthorized|not found"
            + "|no such file|\\bcannot\\b|unable to|✗|✖");
    private static final int FIRST_ERRORS = 8;
    private static final int LAST_ERRORS = 4;
    private static final int TAIL = 15;

    static String withoutTime(String line) {
        return TIMESTAMP.matcher(line).replaceFirst("");
    }

    /** The relevant lines, with {@code …} where some are skipped; empty if the job did not fail. */
    static Optional<String> of(List<String> raw) {
        List<String> lines = raw.stream().map(CiFailure::withoutTime).toList();
        int end = indexOf(lines, JOB_FAILED);
        if (end < 0) {
            return Optional.empty();
        }
        int at = indexOf(lines, STEP_FAILED);
        if (at < 0) {
            // no command failed: the runner says what did, for one an action it could not fetch
            at = indexOf(lines, Pattern.compile("\\[runner]:(?!.*continue-on-error)"));
        }
        if (at < 0) {
            at = end;
        }
        int start = at - 1;
        while (start >= 0 && !STEP_START.matcher(lines.get(start)).find()) {
            start--;
        }
        // the line that bounds the step belongs to the one before, unless it is this step's heading
        start = start < 0 ? 0 : lines.get(start).contains("⭐ Run ") ? start : Math.min(start + 1, at);

        var errors = new ArrayList<Integer>();
        for (int i = start; i <= at; i++) {
            if (ERROR.matcher(lines.get(i)).find()) {
                errors.add(i);
            }
        }
        var keep = new TreeSet<Integer>();
        for (int i = 0; i < errors.size(); i++) {
            if (i < FIRST_ERRORS || i >= errors.size() - LAST_ERRORS) {
                add(keep, errors.get(i) - 1, errors.get(i) + 3, start, at);
            }
        }
        add(keep, at - TAIL, at, start, at);
        if (lines.get(start).contains("⭐ Run ")) {
            keep.add(start);
        }

        var out = new StringBuilder();
        int previous = -1;
        for (int i : keep) {
            if (previous >= 0 && i > previous + 1) {
                out.append("…\n");
            }
            out.append(lines.get(i)).append('\n');
            previous = i;
        }
        return Optional.of(out.toString().stripTrailing());
    }

    private static void add(TreeSet<Integer> keep, int from, int to, int min, int max) {
        for (int i = Math.max(from, min); i <= Math.min(to, max); i++) {
            keep.add(i);
        }
    }

    private static int indexOf(List<String> lines, Pattern pattern) {
        for (int i = 0; i < lines.size(); i++) {
            if (pattern.matcher(lines.get(i)).find()) {
                return i;
            }
        }
        return -1;
    }
}
