package net.dublinux.ignition.move;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import net.dublinux.ignition.docker.DockerCli;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Copies named Docker volumes between two nodes and proves the copies are the same. The source is only ever
 * mounted read-only. Keeps file owners (by number), modes, links and the volume's labels (Compose adopts a
 * volume by them, and finds it by them on {@code down -v}). Extended attributes are not carried.
 */
@Component
public class VolumeCopier {

    private static final Pattern VERSION = Pattern.compile("(\\d+)\\.(\\d+)\\.(\\d+)");
    static final String LABEL = "ignition.move";

    /** One volume as Docker describes it. */
    public record Volume(String name, String driver, boolean plain, Map<String, String> labels) {
        public String project() {
            return labels.getOrDefault("com.docker.compose.project", "");
        }
    }

    private final DockerCli docker;
    private final String helper;
    private final JsonMapper json = JsonMapper.builder().build();
    private static final Duration STALL = Duration.ofMinutes(10);

    public VolumeCopier(DockerCli docker, @Value("${ignition.move.helper-image:debian:12-slim}") String helper) {
        this.docker = docker;
        this.helper = helper;
    }

    /** The helper (GNU tar, sha256sum, du) must be on both nodes before anything is stopped. */
    public void prepare(String host) {
        if (!docker.docker(host, List.of("image", "inspect", helper)).ok()) {
            must(docker.docker(host, List.of("pull", helper)), "pulling " + helper);
        }
    }

    /** Every volume Compose made on this node. */
    public List<Volume> composeVolumes(String host) {
        var ls = docker.docker(host, List.of("volume", "ls", "-q", "--filter", "label=com.docker.compose.project"));
        must(ls, "listing volumes");
        List<String> names = ls.stdout().lines().map(String::strip).filter(s -> !s.isEmpty()).toList();
        if (names.isEmpty()) {
            return List.of();
        }
        List<String> args = new ArrayList<>(List.of("volume", "inspect"));
        args.addAll(names);
        var r = docker.docker(host, args);
        must(r, "inspecting volumes");
        List<Volume> out = new ArrayList<>();
        for (JsonNode v : json.readTree(r.stdout())) {
            Map<String, String> labels = new HashMap<>();
            v.path("Labels").properties().forEach(e -> labels.put(e.getKey(), e.getValue().asText("")));
            String driver = v.path("Driver").asText("");
            out.add(new Volume(v.path("Name").asText(""), driver,
                    driver.equals("local") && v.path("Options").isEmpty(), labels));
        }
        return out;
    }

    public boolean exists(String host, String volume) {
        var r = docker.docker(host, List.of("volume", "ls", "-q", "--filter", "name=^" + volume + "$"));
        must(r, "looking for volume " + volume);
        return r.stdout().lines().anyMatch(l -> l.strip().equals(volume));
    }

    /** Size of each volume in KB. */
    public Map<String, Long> sizesKb(String host, List<String> volumes) {
        Map<String, Long> out = new HashMap<>();
        if (volumes.isEmpty()) {
            return out;
        }
        List<String> args = helperRun("size");
        for (int i = 0; i < volumes.size(); i++) {
            args.addAll(List.of("-v", volumes.get(i) + ":/v/" + i + ":ro"));
        }
        // files can vanish under a live app while they are being counted: that is not an error here
        args.addAll(List.of(helper, "sh", "-c", "du -sk /v/* 2>/dev/null; true"));
        var r = docker.docker(host, args);
        must(r, "measuring volumes");
        for (String line : r.stdout().split("\n")) {
            String[] f = line.strip().split("\\s+");
            if (f.length == 2 && f[1].startsWith("/v/")) {
                out.put(volumes.get(Integer.parseInt(f[1].substring(3))), Long.parseLong(f[0]));
            }
        }
        if (out.size() != volumes.size()) {
            throw new IllegalStateException("could not measure every volume");
        }
        return out;
    }

    /** Free space where the node's Docker keeps its data, in KB. */
    public long freeKb(String host) {
        List<String> args = helperRun("space");
        args.addAll(List.of(helper, "sh", "-c", "df -Pk / | tail -1 | tr -s ' ' | cut -d' ' -f4"));
        var r = docker.docker(host, args);
        must(r, "reading free space");
        return Long.parseLong(r.stdout().strip());
    }

    /** Containers (any project) that are running with this volume mounted. */
    public List<String> runningUsers(String host, String volume) {
        var r = docker.docker(host, List.of("ps", "--filter", "volume=" + volume, "--format", "{{.Names}}"));
        must(r, "checking who uses " + volume);
        return r.stdout().lines().map(String::strip).filter(s -> !s.isEmpty()).toList();
    }

    /** Creates the volume with the source's labels. It must not exist: a copy never lands on top of data. */
    public void create(String host, Volume v) {
        if (exists(host, v.name())) {
            throw new IllegalStateException("volume " + v.name() + " already exists on the new node");
        }
        List<String> args = new ArrayList<>(List.of("volume", "create"));
        v.labels().forEach((k, val) -> args.addAll(List.of("--label", k + "=" + val)));
        args.add(v.name());
        must(docker.docker(host, args), "creating volume " + v.name());
    }

    public void copy(String slug, String fromHost, String toHost, String volume, LongConsumer progress) {
        copy(slug, fromHost, toHost, volume, volume, progress);
    }

    /** As above, into a volume of another name (on the same node or another). */
    public void copy(String slug, String fromHost, String toHost, String volume, String target, LongConsumer progress) {
        List<String> read = reader(slug, volume);
        List<String> write = helperRun(slug);
        write.addAll(List.of("-i", "-v", target + ":/v", helper,
                "sh", "-c", "tar -C /v --numeric-owner -xpf - && sync"));
        must(docker.pipe(fromHost, read, toHost, write, progress, STALL), "copying " + volume);
    }

    /**
     * A digest of everything in the volume: each path with its type, mode, owner and link target, and the
     * content of each file. Equal digests mean equal volumes. (Sockets are skipped, as tar skips them.)
     */
    public String fingerprint(String slug, String host, String volume) {
        List<String> args = helperRun(slug);
        args.addAll(List.of("-v", volume + ":/v:ro", helper, "bash", "-c", """
                set -eo pipefail; cd /v; export LC_ALL=C
                meta=$(find . ! -type s \\( -type f -printf 'f %m %U %G %s %p\\0' -o -printf '%y %m %U %G %p %l\\0' \\) | sort -z | sha256sum | cut -d' ' -f1)
                data=$(find . -type f -print0 | sort -z | xargs -0 -r sha256sum -z | sha256sum | cut -d' ' -f1)
                echo "$(find . -type f -printf x | wc -c) $meta $data"
                """));
        var r = docker.docker(host, args);
        must(r, "checking " + volume);
        String f = r.stdout().strip();
        if (f.split(" ").length != 3) {
            throw new IllegalStateException("checking " + volume + " gave no result");
        }
        return f;
    }

    /** Copies left running by a control plane that died mid-stream. */
    public void killHelpers(String host, String slug) {
        var r = docker.docker(host, List.of("ps", "-aq", "--filter", "label=" + LABEL + "=" + slug));
        List<String> ids = r.stdout().lines().map(String::strip).filter(s -> !s.isEmpty()).toList();
        if (!ids.isEmpty()) {
            List<String> args = new ArrayList<>(List.of("rm", "-f"));
            args.addAll(ids);
            docker.docker(host, args);
        }
    }

    public void remove(String host, String volume) {
        if (exists(host, volume)) {
            must(docker.docker(host, List.of("volume", "rm", volume)), "deleting volume " + volume);
        }
    }

    /** Docker arguments that write the volume to stdout as a tar. */
    public List<String> reader(String slug, String volume) {
        List<String> read = helperRun(slug);
        read.addAll(List.of("-v", volume + ":/v:ro", helper,
                "tar", "-C", "/v", "--numeric-owner", "--format=posix", "--sparse", "-cf", "-", "."));
        return read;
    }

    public static String version(String s) {
        Matcher v = VERSION.matcher(s == null ? "" : s);
        return v.find() ? v.group() : "";
    }

    public static boolean older(String a, String b) {
        String[] x = a.split("\\.");
        String[] y = b.split("\\.");
        for (int i = 0; i < 3; i++) {
            int c = Integer.compare(Integer.parseInt(x[i]), Integer.parseInt(y[i]));
            if (c != 0) {
                return c < 0;
            }
        }
        return false;
    }

    public static String human(long kb) {
        return kb < 1024 ? kb + " KB" : kb < 1024 * 1024 ? "%.1f MB".formatted(kb / 1024.0) : "%.1f GB".formatted(kb / 1048576.0);
    }

    private static List<String> helperRun(String slug) {
        return new ArrayList<>(List.of("run", "--rm", "--network", "none", "--label", LABEL + "=" + slug));
    }

    static void must(DockerCli.Result r, String what) {
        if (!r.ok()) {
            String err = (r.stderr().isBlank() ? r.stdout() : r.stderr()).strip();
            throw new IllegalStateException(what + " failed: " + (err.length() > 600 ? err.substring(0, 600) + "…" : err));
        }
    }
}
