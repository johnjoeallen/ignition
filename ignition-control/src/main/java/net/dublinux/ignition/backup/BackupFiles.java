package net.dublinux.ignition.backup;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.LongConsumer;
import java.util.regex.Pattern;

import net.dublinux.ignition.docker.DockerCli;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import tools.jackson.databind.json.JsonMapper;

/**
 * The backup directory: on a node, reached through that node's Docker with a short-lived helper container, or on
 * any machine reached over SSH, which needs only a POSIX shell, coreutils and gzip.
 *
 * <pre>
 * &lt;path&gt;/.ignition-backups                       marker: without it nothing is read or written, so an unmounted disk
 *                                               is noticed instead of silently filling the disk underneath
 * &lt;path&gt;/&lt;team&gt;/&lt;yyyyMMdd-HHmmss&gt;-&lt;kind&gt;/       one finished backup; unfinished ones are named .partial-&lt;id&gt;
 *     manifest.json                             what is in it, with a fingerprint of each volume's files
 *     private.json                              the team's (encrypted) credentials and its apps' compose files
 *     &lt;volume&gt;.tar.gz
 * &lt;path&gt;/_platform/…/ignition.dump              Ignition's own database, pg_dump custom format
 * </pre>
 */
@Component
public class BackupFiles {

    /** A folder on a node ({@code host} is its Docker endpoint) or on an {@code ssh} machine. Exactly one is set. */
    public record Target(String host, String ssh, String path) {
        public static Target node(String dockerHost, String path) {
            return new Target(dockerHost, null, path);
        }

        public static Target ssh(String destination, String path) {
            return new Target(null, destination, path);
        }
    }

    public record Entry(String name, String project, Map<String, String> labels, long kb, String fingerprint) {}

    public record Manifest(int format, String team, String kind, String createdAt, String node, String forgejoVersion,
                           long storedBytes, List<Entry> volumes) {}

    public record Compose(String app, String channel, String text) {}

    public record Private(Map<String, String> secrets, List<Compose> composes) {}

    /** A finished backup on disk. */
    public record Stored(String dir, Manifest manifest) {}

    private static final Pattern PATH = Pattern.compile("(/[A-Za-z0-9][A-Za-z0-9._-]*)+");
    private static final Pattern DIR = Pattern.compile("[a-z0-9_][a-z0-9-]*[a-z0-9]?/\\d{8}-\\d{6}-(nightly|manual|before-restore)");
    private static final String MARKER = ".ignition-backups";
    private static final Pattern SSH = Pattern.compile("([A-Za-z_][A-Za-z0-9._-]*)@([A-Za-z0-9][A-Za-z0-9.-]*)(?::([0-9]{1,5}))?");
    private static final Duration STALL = Duration.ofMinutes(10);

    private final DockerCli docker;
    private final String helper;
    private final JsonMapper json = JsonMapper.builder().build();

    public BackupFiles(DockerCli docker, @Value("${ignition.move.helper-image:debian:12-slim}") String helper) {
        this.docker = docker;
        this.helper = helper;
    }

    static String requirePath(String path) {
        String p = path == null ? "" : path.strip().replaceAll("/+$", "");
        if (!PATH.matcher(p).matches()) {
            throw new IllegalArgumentException("the folder must be a full path like /srv/ignition-backups");
        }
        return p;
    }

    static String requireSsh(String destination) {
        String d = destination == null ? "" : destination.strip();
        if (!SSH.matcher(d).matches()) {
            throw new IllegalArgumentException("the machine must look like user@host or user@host:port");
        }
        return d;
    }

    /** The command line that runs {@code script} on the machine. */
    static List<String> sshCommand(String destination, String script) {
        var m = SSH.matcher(requireSsh(destination));
        m.matches();
        List<String> c = new ArrayList<>(List.of("ssh", "-o", "BatchMode=yes", "-o", "LogLevel=ERROR", "-o", "ConnectTimeout=15",
                "-o", "ServerAliveInterval=15", "-o", "ServerAliveCountMax=8"));
        if (m.group(3) != null) {
            c.addAll(List.of("-p", m.group(3)));
        }
        c.add(m.group(1) + "@" + m.group(2));
        // the far side's login shell sees one quoted argument, whatever that shell is
        c.add("exec sh -c '" + script.replace("'", "'\\''") + "'");
        return c;
    }

    static String requireDir(String dir) {
        if (dir == null || !DIR.matcher(dir).matches()) {
            throw new IllegalArgumentException("no such backup");
        }
        return dir;
    }

    /** Marks the folder as ours. It must already exist: creating it could hide a disk that isn't mounted. */
    public void adopt(Target t) {
        must(sh(t, "touch " + MARKER + " && chmod 700 ."), "using " + t.path());
    }

    public void check(Target t) {
        must(sh(t, "test -f " + MARKER + " || { echo 'the backup folder is there but not marked as one: is its disk mounted?' >&2; exit 1; }"),
                "opening the backup folder " + t.path());
    }

    /** The name of an SSH target's machine. */
    public String hostname(Target t) {
        var r = sh(t, "hostname");
        must(r, "asking the machine its name");
        return r.stdout().strip();
    }

    public long freeKb(Target t) {
        var r = sh(t, "df -Pk . | tail -1 | tr -s ' ' | cut -d' ' -f4");
        must(r, "reading free space");
        return Long.parseLong(r.stdout().strip());
    }

    public List<Stored> list(Target t) {
        check(t);
        var r = sh(t, "for f in */*/manifest.json; do test -f \"$f\" || continue; printf '%s\\t' \"${f%/manifest.json}\"; cat \"$f\"; echo; done");
        must(r, "listing backups");
        List<Stored> out = new ArrayList<>();
        for (String line : r.stdout().split("\n")) {
            String[] f = line.split("\t", 2);
            if (f.length == 2 && DIR.matcher(f[0]).matches()) {
                out.add(new Stored(f[0], json.readValue(f[1], Manifest.class)));
            }
        }
        out.sort(Comparator.comparing((Stored s) -> s.dir().substring(s.dir().indexOf('/') + 1)).reversed());
        return out;
    }

    public Manifest manifest(Target t, String dir) {
        check(t);
        var r = sh(t, "cat " + requireDir(dir) + "/manifest.json");
        must(r, "reading the backup " + dir);
        return json.readValue(r.stdout(), Manifest.class);
    }

    public Private secrets(Target t, String dir) {
        var r = sh(t, "cat " + requireDir(dir) + "/private.json");
        must(r, "reading the backup " + dir);
        return json.readValue(r.stdout(), Private.class);
    }

    private static String partial(BackupRun run) {
        return run.slug + "/.partial-" + run.id;
    }

    public void begin(Target t, BackupRun run) {
        must(sh(t, "umask 077; mkdir -p " + partial(run)), "creating the backup folder");
    }

    /** {@code docker <fromArgs>}'s output, stored in the unfinished backup ({@code gzip}ped here if asked). */
    public void store(Target t, BackupRun run, String file, boolean gzip, String fromHost, List<String> fromArgs, LongConsumer progress) {
        List<String> to = command(t, true, "umask 077; " + (gzip ? "gzip -1" : "cat") + " > " + partial(run) + "/" + file);
        must(docker.pipeCommands(DockerCli.command(fromHost, fromArgs), to, progress, STALL), "saving " + file);
    }

    /** Reads a stored file through to the end: gzip's own checksum catches one that has gone bad. */
    public void test(Target t, String dir, String volume) {
        must(sh(t, "gzip -t " + requireDir(dir) + "/" + volume + ".tar.gz"), "checking the stored copy of " + volume);
    }

    /** Unpacks into a volume, replacing whatever it holds. */
    public void unpack(Target t, BackupRun run, String dir, String tag, String toHost, String volume, LongConsumer progress) {
        String from = dir == null ? partial(run) : requireDir(dir);
        List<String> write = DockerCli.command(toHost, List.of("run", "--rm", "-i", "--network", "none", "--label",
                "ignition.move=" + tag, "-v", volumeMount(run, dir, volume), helper, "bash", "-c",
                "set -eo pipefail; find /v -mindepth 1 -delete; gzip -dc | tar -C /v --numeric-owner -xpf -; sync"));
        must(docker.pipeCommands(command(t, false, "cat " + from + "/" + volume + ".tar.gz"), write, progress, STALL),
                "unpacking " + volume);
    }

    /** Test-unpacking an unfinished backup goes to a scratch volume, never the real one. */
    private static String volumeMount(BackupRun run, String dir, String volume) {
        return (dir == null ? scratch(run) : volume) + ":/v";
    }

    static String scratch(BackupRun run) {
        return "ignition-backup-check-" + run.id;
    }

    /** Pipes the stored, unfinished {@code file} into {@code docker <toArgs>}. */
    public void feed(Target t, BackupRun run, String file, String toHost, List<String> toArgs) {
        must(docker.pipeCommands(command(t, false, "cat " + partial(run) + "/" + file), DockerCli.command(toHost, toArgs), n -> { }, STALL),
                "test-reading " + file);
    }

    /** Writes the manifest and gives the backup its final name; only now does it exist as far as anyone can see. */
    public void finish(Target t, BackupRun run, String dir, Manifest m, Private p) {
        String at = partial(run);
        var size = sh(t, "du -sk " + at + " | cut -f1");
        must(size, "measuring the backup");
        var sized = new Manifest(m.format(), m.team(), m.kind(), m.createdAt(), m.node(), m.forgejoVersion(),
                Long.parseLong(size.stdout().strip()) * 1024, m.volumes());
        put(t, at + "/private.json", json.writeValueAsString(p));
        put(t, at + "/manifest.json", json.writeValueAsString(sized));
        must(sh(t, "sync; test ! -e " + requireDir(dir) + " && mv " + at + " " + dir + " && sync"), "finishing the backup");
    }

    private void put(Target t, String file, String text) {
        must(docker.exec(command(t, true, "umask 077; cat > " + file), text), "writing " + file);
    }

    public void discard(Target t, BackupRun run) {
        must(sh(t, "rm -rf " + partial(run)), "clearing the unfinished backup");
    }

    public void delete(Target t, String dir) {
        check(t);
        must(sh(t, "rm -rf " + requireDir(dir)), "deleting " + dir);
    }

    private DockerCli.Result sh(Target t, String script) {
        return docker.exec(command(t, false, script), null);
    }

    /** The command line that runs {@code script} inside the backup folder, which must exist. */
    private List<String> command(Target t, boolean stdin, String script) {
        if (t.ssh() != null) {
            return sshCommand(t.ssh(), "set -e; cd " + requirePath(t.path()) + "; " + script);
        }
        List<String> a = new ArrayList<>(List.of("run", "--rm"));
        if (stdin) {
            a.add("-i");
        }
        // --mount, not -v: a missing folder is an error rather than created on the spot
        a.addAll(List.of("--network", "none", "--mount", "type=bind,src=" + t.path() + ",dst=/b", helper, "bash", "-c",
                "set -eo pipefail; cd /b; " + script));
        return DockerCli.command(t.host(), a);
    }

    private static void must(DockerCli.Result r, String what) {
        if (!r.ok()) {
            String err = (r.stderr().isBlank() ? r.stdout() : r.stderr()).strip();
            throw new IllegalStateException(what + " failed: " + (err.length() > 500 ? err.substring(0, 500) + "…" : err));
        }
    }
}
