package net.dublinux.ignition.node;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.TimeUnit;

import net.dublinux.ignition.config.IgnitionProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * The controller's own SSH identity for {@code ssh://} nodes. Generated once
 * at startup under {@code <work-dir>/control/ssh/} (an existing key is never
 * touched) and picked up by the {@code ssh} client through
 * {@code /etc/ssh/ssh_config.d/ignition.conf} (see the Dockerfile). The public
 * half is shown to platform admins on the Nodes pages so they can authorize it
 * on a node ({@code scripts/init-node.sh --pubkey}).
 */
@Component
public class NodeSshKey {

    private static final Logger log = LoggerFactory.getLogger(NodeSshKey.class);

    private final Path dir;

    public NodeSshKey(IgnitionProperties props) {
        this.dir = props.getWorkDir().resolve("control").resolve("ssh");
    }

    private Path privateKey() { return dir.resolve("id_ed25519"); }
    private Path publicKey() { return dir.resolve("id_ed25519.pub"); }

    @EventListener(ApplicationReadyEvent.class)
    public void ensure() {
        try {
            if (Files.exists(privateKey())) {
                if (!Files.exists(publicKey())) {
                    // private key kept; re-derive the public half
                    run("sh", "-c", "ssh-keygen -y -f '" + privateKey() + "' > '" + publicKey() + "'");
                }
                return;
            }
            Files.createDirectories(dir);
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
            run("ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-C", "ignition-control", "-f", privateKey().toString());
            log.info("generated controller SSH key {}", publicKey());
        } catch (IOException | RuntimeException e) {
            log.error("could not ensure the controller SSH key", e);
        }
    }

    /** The public key line, or empty if there isn't one (yet). */
    public String publicKeyText() {
        try {
            return Files.exists(publicKey()) ? Files.readString(publicKey(), StandardCharsets.UTF_8).strip() : "";
        } catch (IOException e) {
            return "";
        }
    }

    private static void run(String... cmd) throws IOException {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        try {
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            if (!p.waitFor(30, TimeUnit.SECONDS) || p.exitValue() != 0) {
                p.destroyForcibly();
                throw new IOException(String.join(" ", cmd) + " failed: " + out.strip());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        }
    }
}
