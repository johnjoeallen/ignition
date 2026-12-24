package net.dublinux.ignition.docker;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Runs the {@code docker} CLI against a node's daemon — {@code -H <endpoint>}
 * for anything other than {@code local}. All compose operations go through
 * here (see DESIGN.md "Docker engine access"): the same commands the shell
 * scripts run today, so the SSH-safe {@code compose cp} trick carries over.
 */
@Component
public class DockerCli {

    private static final Logger log = LoggerFactory.getLogger(DockerCli.class);

    public record Result(int exitCode, String stdout, String stderr) {
        public boolean ok() {
            return exitCode == 0;
        }
    }

    /** {@code docker [-H <endpoint>] <args...>} */
    public Result docker(String dockerHost, List<String> args) {
        return docker(dockerHost, args, null);
    }

    /**
     * {@code docker [-H <endpoint>] <args...>} with {@code stdin} piped to the
     * process (then closed) — for {@code docker login --password-stdin}, which
     * keeps the token off the argv and out of any command log.
     */
    public Result docker(String dockerHost, List<String> args, String stdin) {
        List<String> cmd = new ArrayList<>();
        cmd.add("docker");
        if (dockerHost != null && !dockerHost.isBlank() && !dockerHost.equals("local")) {
            cmd.add("-H");
            cmd.add(dockerHost);
        }
        cmd.addAll(args);
        return run(cmd, stdin);
    }

    /** Default wait for a docker/compose command. */
    private static final int DEFAULT_TIMEOUT_S = 120;
    /** {@code compose up} can spend this long pulling several images on a cold node. */
    private static final int COMPOSE_UP_TIMEOUT_S = 600;

    /** {@code docker [-H …] compose -p <project> [-f <file>] <args...>} */
    public Result compose(String dockerHost, String project, String composeFile, String... args) {
        return compose(DEFAULT_TIMEOUT_S, dockerHost, project, composeFile, args);
    }

    /** {@code docker compose -p <project> -f <file> up -d --pull always --remove-orphans}, long timeout. */
    public Result composeUp(String dockerHost, String project, String composeFile) {
        return compose(COMPOSE_UP_TIMEOUT_S, dockerHost, project, composeFile,
                "up", "-d", "--pull", "always", "--remove-orphans");
    }

    private Result compose(int timeoutSeconds, String dockerHost, String project,
                           String composeFile, String... args) {
        List<String> a = new ArrayList<>(List.of("compose", "-p", project));
        if (composeFile != null && !composeFile.isBlank()) {
            a.add("-f");
            a.add(composeFile);
        }
        a.addAll(List.of(args));
        List<String> cmd = new ArrayList<>();
        cmd.add("docker");
        if (dockerHost != null && !dockerHost.isBlank() && !dockerHost.equals("local")) {
            cmd.add("-H");
            cmd.add(dockerHost);
        }
        cmd.addAll(a);
        return run(cmd, null, timeoutSeconds);
    }

    /**
     * {@code docker [-H from] <fromArgs> | docker [-H to] <toArgs>}, through this process. Ok only if
     * <em>both</em> ends succeed. {@code progress} gets the bytes passed so far; if nothing passes for
     * {@code stall} both ends are killed. There is no limit on the total time.
     */
    public Result pipe(String fromHost, List<String> fromArgs, String toHost, List<String> toArgs,
                       java.util.function.LongConsumer progress, java.time.Duration stall) {
        return pipeCommands(command(fromHost, fromArgs), command(toHost, toArgs), progress, stall);
    }

    /** {@link #pipe} between any two commands, for an end that isn't Docker (backups over SSH). */
    public Result pipeCommands(List<String> fromCommand, List<String> toCommand,
                               java.util.function.LongConsumer progress, java.time.Duration stall) {
        Process from = null;
        Process to = null;
        var stop = new java.util.concurrent.atomic.AtomicBoolean();
        var stalled = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            from = process(fromCommand).start();
            to = process(toCommand).start();
            from.getOutputStream().close();
            final Process src = from;
            final Process dst = to;
            var srcErr = java.util.concurrent.CompletableFuture.supplyAsync(() -> text(src.getErrorStream()));
            var dstErr = java.util.concurrent.CompletableFuture.supplyAsync(() -> text(dst.getErrorStream()));
            var dstOut = java.util.concurrent.CompletableFuture.supplyAsync(() -> text(dst.getInputStream()));
            var last = new java.util.concurrent.atomic.AtomicLong(System.nanoTime());
            Thread.ofVirtual().name("docker-pipe-watch").start(() -> {
                while (!stop.get()) {
                    if (System.nanoTime() - last.get() > stall.toNanos()) {
                        stalled.set(true);
                        src.destroyForcibly();
                        dst.destroyForcibly();
                        return;
                    }
                    try {
                        Thread.sleep(500);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            });
            String broken = "";
            long total = 0;
            byte[] buf = new byte[1 << 16];
            try (var in = from.getInputStream(); var out = to.getOutputStream()) {
                for (int n; (n = in.read(buf)) > 0; ) {
                    out.write(buf, 0, n);
                    total += n;
                    last.set(System.nanoTime());
                    progress.accept(total);
                }
            } catch (IOException e) {
                broken = "the stream broke: " + e.getMessage();
                from.destroy();
            }
            // the receiver still has to write out what it buffered
            int a = from.waitFor();
            int b = to.waitFor();
            stop.set(true);
            if (stalled.get()) {
                return new Result(-1, dstOut.join(), "nothing was transferred for " + stall.toMinutes() + " minutes");
            }
            if (a == 0 && b == 0 && broken.isEmpty()) {
                return new Result(0, dstOut.join(), "");
            }
            return new Result(a != 0 ? a : b != 0 ? b : -1, dstOut.join(),
                    (broken + " reading: " + srcErr.join().strip() + " writing: " + dstErr.join().strip()).strip());
        } catch (IOException e) {
            return new Result(-1, "", "docker not runnable: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(-1, "", "interrupted");
        } finally {
            stop.set(true);
            if (from != null) {
                from.destroy();
            }
            if (to != null) {
                to.destroy();
            }
        }
    }

    /** Runs any command, with {@code stdin} if given. */
    public Result exec(List<String> command, String stdin) {
        return run(command, stdin);
    }

    /** The {@code docker} command line for a daemon. */
    public static List<String> command(String dockerHost, List<String> args) {
        List<String> cmd = new ArrayList<>();
        cmd.add("docker");
        if (dockerHost != null && !dockerHost.isBlank() && !dockerHost.equals("local")) {
            cmd.add("-H");
            cmd.add(dockerHost);
        }
        cmd.addAll(args);
        return cmd;
    }

    private static String text(java.io.InputStream in) {
        try {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "";
        }
    }

    /**
     * Docker gets only what it needs from our environment. Compose fills {@code ${VAR}} in a file from it, and the
     * control plane's holds the platform's keys.
     */
    static ProcessBuilder process(List<String> cmd) {
        var builder = new ProcessBuilder(cmd);
        if (cmd.get(0).equals("docker")) {
            builder.environment().keySet().removeIf(k -> !dockerMayRead(k));
        }
        return builder;
    }

    static boolean dockerMayRead(String name) {
        return name.startsWith("DOCKER_") || name.startsWith("XDG_") || name.toUpperCase(java.util.Locale.ROOT).endsWith("_PROXY")
                || List.of("PATH", "HOME", "USER", "TMPDIR", "LANG", "SSH_AUTH_SOCK").contains(name);
    }

    private Result run(List<String> cmd, String stdin) {
        return run(cmd, stdin, DEFAULT_TIMEOUT_S);
    }

    private Result run(List<String> cmd, String stdin, int timeoutSeconds) {
        try {
            Process p = process(cmd).redirectErrorStream(false).start();
            if (stdin != null) {
                try (var os = p.getOutputStream()) {
                    os.write(stdin.getBytes(StandardCharsets.UTF_8));
                }
            } else {
                p.getOutputStream().close();
            }
            // drain stderr alongside stdout — read one after the other, a command
            // that fills the stderr pipe (e.g. `docker logs` of a chatty container) blocks forever
            var errF = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try {
                    return new String(p.getErrorStream().readAllBytes());
                } catch (IOException e) {
                    return "";
                }
            });
            String out = new String(p.getInputStream().readAllBytes());
            String err = errF.join();
            boolean done = p.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!done) {
                p.destroyForcibly();
                return new Result(-1, out, "timed out: " + String.join(" ", cmd));
            }
            int code = p.exitValue();
            if (code != 0) {
                log.debug("{} -> {} : {}", String.join(" ", cmd), code, err.strip());
            }
            return new Result(code, out, err);
        } catch (IOException e) {
            return new Result(-1, "", "docker not runnable: " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(-1, "", "interrupted");
        }
    }
}
