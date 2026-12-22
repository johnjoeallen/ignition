package net.dublinux.ignition.web;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import net.dublinux.ignition.backup.BackupRun;
import net.dublinux.ignition.backup.BackupService;
import net.dublinux.ignition.node.NodeRepository;
import net.dublinux.ignition.zone.Zone;
import net.dublinux.ignition.zone.ZoneRepository;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

/** Backups. Platform admin only: the catch-all rule in {@code SecurityConfig} covers {@code /backups/**}. */
@Controller
public class BackupsController {

    private final BackupService backups;
    private final NodeRepository nodes;
    private final ZoneRepository zones;
    private final net.dublinux.ignition.node.NodeSshKey sshKey;

    public BackupsController(BackupService backups, NodeRepository nodes, ZoneRepository zones,
                             net.dublinux.ignition.node.NodeSshKey sshKey) {
        this.sshKey = sshKey;
        this.backups = backups;
        this.nodes = nodes;
        this.zones = zones;
    }

    @GetMapping("/backups")
    public String page(Model model) {
        var settings = backups.settings().orElse(null);
        model.addAttribute("settings", settings);
        model.addAttribute("sshPublicKey", sshKey.publicKeyText());
        model.addAttribute("nodes", nodes.findAll());
        model.addAttribute("teams", zones.findAll().stream().map(Zone::slug).sorted().toList());
        model.addAttribute("serverZone", BackupService.serverZone());
        model.addAttribute("runs", backups.recent());
        if (settings != null) {
            model.addAttribute("sameMachine", backups.sameMachine());
            try {
                model.addAttribute("stored", backups.list());
            } catch (RuntimeException e) {
                model.addAttribute("storedError", e.getMessage());
            }
        }
        return "backups";
    }

    @PostMapping("/backups/settings")
    public String configure(@RequestParam(defaultValue = "") String node, @RequestParam(defaultValue = "") String ssh,
                            @RequestParam String path,
                            @RequestParam(required = false) String nightlyAt, @RequestParam(defaultValue = "7") int keep) {
        return act("saved", () -> backups.configure(node, ssh, path, nightlyAt, keep));
    }

    /** {@code team} is a slug, {@code _platform}, or blank for everything. */
    @PostMapping("/backups/run")
    public String run(@RequestParam(defaultValue = "") String team) {
        return act("backup queued", () -> {
            if (!team.isBlank()) {
                backups.backup(team);
                return;
            }
            zones.findAll().stream().map(Zone::slug).sorted().forEach(backups::backup);
            backups.backup(BackupRun.PLATFORM);
        });
    }

    @PostMapping("/backups/restore")
    public String restore(@RequestParam String dir, @RequestParam(required = false) List<String> volume,
                          @RequestParam(defaultValue = "") String name) {
        return act("restore queued", () -> backups.restore(dir, volume, name));
    }

    @PostMapping("/backups/delete")
    public String delete(@RequestParam String dir) {
        return act("deleted " + dir, () -> backups.delete(dir));
    }

    @PostMapping("/backups/runs/{id}/retry")
    public String retry(@PathVariable UUID id) {
        return act("trying again", () -> backups.retry(id));
    }

    /** For the page to follow what is running. */
    @GetMapping("/backups/runs")
    @ResponseBody
    public List<Map<String, String>> runs() {
        return backups.recent().stream()
                .map(r -> Map.of("id", r.id.toString(), "state", r.state.name(), "message", r.message)).toList();
    }

    private static String act(String done, Runnable action) {
        String msg = done;
        try {
            action.run();
        } catch (RuntimeException e) {
            msg = e.getMessage();
        }
        return "redirect:/backups?m=" + URLEncoder.encode(String.valueOf(msg), StandardCharsets.UTF_8);
    }
}
