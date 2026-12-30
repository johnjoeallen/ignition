package net.dublinux.ignition.web;

import java.util.List;
import java.util.Map;

import net.dublinux.ignition.app.AppService;
import net.dublinux.ignition.auth.CurrentUser;
import net.dublinux.ignition.auth.ZoneAccessService;
import net.dublinux.ignition.node.Node;
import net.dublinux.ignition.node.NodeService;
import net.dublinux.ignition.node.NodeSshKey;
import net.dublinux.ignition.provisioning.ProvisioningService;
import net.dublinux.ignition.zone.TeamNameSuggester;
import net.dublinux.ignition.zone.ZoneService;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseBody;

/**
 * The platform-admin views on the one console, at the bare {@code <BASE_DOMAIN>}.
 * Nodes (register / drain / remove), zones (provision / move / destroy), apps
 * (stop). The roster (bulk create/destroy) and a "sweep now" button land next
 * (DESIGN.md step 7).
 */
@Controller
public class PlatformConsoleController {

    private final NodeService nodes;
    private final NodeSshKey sshKey;
    private final ZoneService zones;
    private final AppService apps;
    private final ProvisioningService provisioning;
    private final CurrentUser currentUser;
    private final ZoneAccessService access;
    private final TeamNameSuggester nameSuggester;
    private final net.dublinux.ignition.zone.QuotaService quotas;
    private final net.dublinux.ignition.upgrade.ForgejoUpgradeService upgrades;
    private final net.dublinux.ignition.move.TeamMoveService moves;
    private final net.dublinux.ignition.backup.BackupService backups;
    private final net.dublinux.ignition.zone.GitSettingsRollout gitSettings;

    public PlatformConsoleController(NodeService nodes, NodeSshKey sshKey, ZoneService zones, AppService apps,
                                     ProvisioningService provisioning, CurrentUser currentUser,
                                     ZoneAccessService access, TeamNameSuggester nameSuggester,
                                     net.dublinux.ignition.zone.QuotaService quotas,
                                     net.dublinux.ignition.upgrade.ForgejoUpgradeService upgrades,
                                     net.dublinux.ignition.move.TeamMoveService moves,
                                     net.dublinux.ignition.backup.BackupService backups,
                                     net.dublinux.ignition.zone.GitSettingsRollout gitSettings) {
        this.gitSettings = gitSettings;
        this.backups = backups;
        this.moves = moves;
        this.quotas = quotas;
        this.upgrades = upgrades;
        this.nodes = nodes;
        this.sshKey = sshKey;
        this.zones = zones;
        this.apps = apps;
        this.provisioning = provisioning;
        this.currentUser = currentUser;
        this.access = access;
        this.nameSuggester = nameSuggester;
    }

    @GetMapping("/nodes")
    public String nodes(Model model) {
        List<NodeRow> nodeRows = nodes.list().stream().map(n -> {
            var a = nodes.allocation(n.name());
            return new NodeRow(n, a.cpus(), a.memGb(), a.zones());
        }).toList();
        model.addAttribute("nodes", nodeRows);
        model.addAttribute("sshPublicKey", sshKey.publicKeyText());
        return "nodes";
    }

    /**
     * The landing page every login redirects to — one template for every
     * role, not two different pages, so a platform admin's own teams look
     * the same as anyone else's: same columns, same "your role" badge, same
     * team links. Only the platform-admin-only bits (every other team, New
     * team / Roster, move / destroy) differ, gated on {@code isPlatformAdmin}
     * in the template itself.
     */
    @GetMapping("/")
    public String home(Model model) {
        boolean admin = currentUser.isPlatformAdmin();
        var userId = currentUser.get().map(u -> u.id()).orElse(null);
        Map<String, net.dublinux.ignition.auth.ZoneMember.Role> myRoles = userId == null ? Map.of()
                : access.zonesFor(userId).stream().collect(java.util.stream.Collectors.toMap(
                        ZoneAccessService.MyZone::slug, ZoneAccessService.MyZone::role));

        List<net.dublinux.ignition.zone.Zone> zoneList = admin
                ? zones.list()
                : zones.list().stream().filter(z -> myRoles.containsKey(z.slug())).toList();

        List<NodeRow> nodeRows = nodes.list().stream().map(n -> {
            var a = nodes.allocation(n.name());
            return new NodeRow(n, a.cpus(), a.memGb(), a.zones());
        }).toList();
        Map<String, ProvisioningService.Status> provisioningRows = new java.util.LinkedHashMap<>();
        zoneList.forEach(z -> provisioning.status(z.slug()).ifPresent(s -> provisioningRows.put(z.slug(), s)));

        if (admin) {
            Map<String, net.dublinux.ignition.upgrade.ForgejoUpgradeService.Availability> upgradable = new java.util.LinkedHashMap<>();
            Map<String, net.dublinux.ignition.upgrade.ForgejoUpgrade> lastUpgrade = new java.util.LinkedHashMap<>();
            zoneList.forEach(z -> {
                upgradable.put(z.slug(), upgrades.availability(z));
                upgrades.last(z.slug()).ifPresent(u -> lastUpgrade.put(z.slug(), u));
            });
            // reopen the progress panel for an upgrade that is still running, or finished but not yet seen
            String openUpgrade = lastUpgrade.entrySet().stream()
                    .filter(e -> e.getValue().state().active() || !e.getValue().acknowledged())
                    .map(Map.Entry::getKey).findFirst().orElse("");
            model.addAttribute("openUpgrade", openUpgrade);
            Map<String, net.dublinux.ignition.move.TeamMove> lastMove = new java.util.LinkedHashMap<>();
            zoneList.forEach(z -> moves.last(z.slug()).ifPresent(m -> lastMove.put(z.slug(), m)));
            model.addAttribute("lastMove", lastMove);
            model.addAttribute("upgradable", upgradable);
            model.addAttribute("lastUpgrade", lastUpgrade);
            model.addAttribute("gitSettings", gitSettings.status());
        }
        model.addAttribute("nodeNames", nodeRows.stream().map(r -> r.node().name()).toList());
        model.addAttribute("nodeRows", nodeRows);
        model.addAttribute("zones", zoneList);
        model.addAttribute("myRoles", myRoles);
        model.addAttribute("provisioning", provisioningRows);
        return "teams";
    }

    @GetMapping("/teams/new")
    public String newZone(Model model) {
        var suggestion = nameSuggester.suggest();
        model.addAttribute("suggestedName", suggestion.name());
        model.addAttribute("suggestedSlug", suggestion.slug());
        addNodeChoices(model);
        return "zone-form";
    }

    /** Nodes for the provision form's dropdown, with free CPU so the choice is informed. */
    private void addNodeChoices(Model model) {
        model.addAttribute("nodeChoices", nodes.list().stream().map(n -> {
            var a = nodes.allocation(n.name());
            return new NodeRow(n, a.cpus(), a.memGb(), a.zones());
        }).toList());
    }

    /** A fresh, still-available name/slug pair for the "suggest another" button — never one already taken. */
    @GetMapping("/teams/suggest-name")
    @ResponseBody
    public Map<String, String> suggestName() {
        var suggestion = nameSuggester.suggest();
        return Map.of("name", suggestion.name(), "slug", suggestion.slug());
    }

    @PostMapping("/teams")
    public String createZone(@RequestParam String slug,
                             @RequestParam(required = false, defaultValue = "") String node,
                             @RequestParam(required = false, defaultValue = "") String label,
                             Model model) {
        try {
            var creator = currentUser.get().map(u -> u.id()).orElse(null);
            provisioning.submit(slug.strip(), node.strip(), label.strip(), creator);
            return "redirect:/?m=provisioning+" + slug.strip();
        } catch (RuntimeException e) {
            model.addAttribute("error", e.getMessage());
            addNodeChoices(model);
            return "zone-form";
        }
    }

    @GetMapping("/teams/{slug}/status")
    @ResponseBody
    public ResponseEntity<Map<String, String>> zoneStatus(@PathVariable String slug) {
        return provisioning.status(slug)
                .map(s -> ResponseEntity.ok(Map.of("state", s.state().name(), "message", s.message())))
                .orElse(ResponseEntity.notFound().build());
    }

    /** The version a team's Forgejo reports right now — the teams page fills its "git" cell from this. */
    @GetMapping("/teams/{slug}/git-version")
    @ResponseBody
    public Map<String, String> gitVersion(@PathVariable String slug) {
        return Map.of("version", upgrades.runningVersion(slug).orElse(""));
    }

    /** Platform admin: upgrade a team's Forgejo to the newest LTS line. Backs up first; restores itself on failure. */
    @PostMapping("/teams/{slug}/git-upgrade")
    public String upgradeGit(@PathVariable String slug) {
        try {
            upgrades.start(slug);
            return "redirect:/?m=" + enc("upgrading " + slug + "'s git — it waits for running CI jobs to finish, takes a restore point, and restores it if anything fails");
        } catch (RuntimeException e) {
            return "redirect:/?m=" + enc(e.getMessage());
        }
    }

    /** Same as {@link #upgradeGit}, for the progress panel: answers JSON instead of redirecting. */
    @PostMapping("/teams/{slug}/git-upgrade/start")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> startGitUpgrade(@PathVariable String slug) {
        try {
            upgrades.start(slug);
            return ResponseEntity.ok(Map.of("ok", true));
        } catch (RuntimeException e) {
            return ResponseEntity.status(409).body(Map.of("ok", false, "message", String.valueOf(e.getMessage())));
        }
    }

    /** The latest upgrade's steps — the progress panel polls this. */
    @GetMapping("/teams/{slug}/git-upgrade/progress")
    @ResponseBody
    public ResponseEntity<net.dublinux.ignition.upgrade.ForgejoUpgradeService.Progress> gitUpgradeProgress(@PathVariable String slug) {
        return upgrades.progress(slug).map(ResponseEntity::ok).orElse(ResponseEntity.notFound().build());
    }

    /** The panel's OK: the finished upgrade has been seen, so the console stops reopening it. */
    @PostMapping("/teams/{slug}/git-upgrade/ack")
    @ResponseBody
    public Map<String, Object> ackGitUpgrade(@PathVariable String slug) {
        upgrades.acknowledge(slug);
        return Map.of("ok", true);
    }

    /** Cancel from the panel (JSON). */
    @PostMapping("/teams/{slug}/git-upgrade/abort")
    @ResponseBody
    public ResponseEntity<Map<String, Object>> cancelGitUpgradeJson(@PathVariable String slug) {
        try {
            upgrades.cancel(slug);
            return ResponseEntity.ok(Map.of("ok", true));
        } catch (RuntimeException e) {
            return ResponseEntity.status(409).body(Map.of("ok", false, "message", String.valueOf(e.getMessage())));
        }
    }

    /** Cancel an upgrade that is still waiting for the team's CI jobs to finish (nothing has been touched yet). */
    @PostMapping("/teams/{slug}/git-upgrade/cancel")
    public String cancelGitUpgrade(@PathVariable String slug) {
        try {
            upgrades.cancel(slug);
            return "redirect:/?m=" + enc("cancelled " + slug + "'s git upgrade");
        } catch (RuntimeException e) {
            return "redirect:/?m=" + enc(e.getMessage());
        }
    }

    /** Looks for newer Forgejo patches of every team's LTS line, in the background. */
    @PostMapping("/upgrades/check")
    public String checkForGitUpdates() {
        upgrades.refreshUpdatesAsync();
        return "redirect:/?m=" + enc("checking for Forgejo updates — refresh in a minute");
    }

    /** Recreates each team's Forgejo where its settings are out of date (turns LFS on for existing teams). */
    @PostMapping("/git-settings/apply")
    public String applyGitSettings() {
        return "redirect:/?m=" + enc(gitSettings.start(upgrades::running)
                ? "applying git settings to every team in the background — refresh to see progress"
                : "git settings are already being applied");
    }

    @PostMapping("/teams/{slug}/destroy")
    public String destroyZone(@PathVariable String slug) {
        if (upgrades.running(slug)) {
            return "redirect:/?m=" + enc("can't destroy " + slug + " while its git is being upgraded");
        }
        try {
            zones.destroy(slug);
            return "redirect:/?m=" + slug + "+destroyed";
        } catch (RuntimeException e) {
            return "redirect:/?m=" + enc(e.getMessage());
        }
    }

    // --- moving a team to another node (JSON, for the dialog in team-move.js) ---

    /** What the move would copy, and anything in its way. Changes nothing. */
    @GetMapping("/teams/{slug}/move/preflight")
    @ResponseBody
    public ResponseEntity<Object> movePreflight(@PathVariable String slug, @RequestParam String node) {
        try {
            return ResponseEntity.ok(moves.preflight(slug, node.strip()));
        } catch (RuntimeException e) {
            return refused(e);
        }
    }

    @PostMapping("/teams/{slug}/move")
    @ResponseBody
    public ResponseEntity<Object> moveZone(@PathVariable String slug, @RequestParam String node) {
        return moveAction(() -> moves.start(slug, node.strip()));
    }

    @GetMapping("/teams/{slug}/move/progress")
    @ResponseBody
    public ResponseEntity<net.dublinux.ignition.move.TeamMoveService.Progress> moveProgress(@PathVariable String slug) {
        return moves.progress(slug).map(ResponseEntity::ok).orElse(ResponseEntity.notFound().build());
    }

    /** Is the old node quiet and everything answering — shown before a move is confirmed. */
    @GetMapping("/teams/{slug}/move/check")
    @ResponseBody
    public ResponseEntity<Object> checkMove(@PathVariable String slug) {
        try {
            return ResponseEntity.ok(moves.check(slug));
        } catch (RuntimeException e) {
            return refused(e);
        }
    }

    @PostMapping("/teams/{slug}/move/cancel")
    @ResponseBody
    public ResponseEntity<Object> cancelMove(@PathVariable String slug) {
        return moveAction(() -> moves.cancel(slug));
    }

    /** Go back to the untouched copy on the old node. */
    @PostMapping("/teams/{slug}/move/revert")
    @ResponseBody
    public ResponseEntity<Object> revertMove(@PathVariable String slug) {
        return moveAction(() -> moves.revert(slug));
    }

    /** The move is good: delete the copy that isn't live. {@code name} is the team's name, typed. */
    @PostMapping("/teams/{slug}/move/confirm")
    @ResponseBody
    public ResponseEntity<Object> confirmMove(@PathVariable String slug, @RequestParam(defaultValue = "") String name) {
        return moveAction(() -> moves.confirm(slug, name));
    }

    @PostMapping("/teams/{slug}/move/retry")
    @ResponseBody
    public ResponseEntity<Object> retryMove(@PathVariable String slug) {
        return moveAction(() -> moves.retry(slug));
    }

    private static ResponseEntity<Object> moveAction(Runnable action) {
        try {
            action.run();
            return ResponseEntity.ok(Map.of("ok", true));
        } catch (RuntimeException e) {
            return refused(e);
        }
    }

    private static ResponseEntity<Object> refused(RuntimeException e) {
        return ResponseEntity.status(409).body(Map.of("ok", false, "message", String.valueOf(e.getMessage())));
    }

    /** Platform admin: a team's CPU / memory limits (blank = platform default). */
    @GetMapping("/teams/{slug}/resources")
    public String resources(@PathVariable String slug, Model model) {
        return resourcesPage(slug, quotas.limits(slug), model);
    }

    private String resourcesPage(String slug, net.dublinux.ignition.zone.ZoneLimits shown, Model model) {
        var zone = zones.get(slug).orElseThrow(() -> new IllegalArgumentException("no such team: " + slug));
        var node = nodes.get(zone.node());
        var alloc = nodes.allocation(zone.node());
        model.addAttribute("zone", zone);
        model.addAttribute("limits", shown);
        model.addAttribute("defaults", quotas.defaults());
        model.addAttribute("node", node);
        model.addAttribute("alloc", alloc);
        return "resources";
    }

    @PostMapping("/teams/{slug}/resources")
    public String saveResources(@PathVariable String slug,
                                @RequestParam double cpuForgejo, @RequestParam String memForgejo,
                                @RequestParam double cpuDind, @RequestParam String memDind,
                                @RequestParam double cpuRunner, @RequestParam String memRunner,
                                @RequestParam double cpuApp, @RequestParam String memApp,
                                @RequestParam double cpuSvc, @RequestParam String memSvc,
                                @RequestParam(required = false) String reset, Model model) {
        var wanted = new net.dublinux.ignition.zone.ZoneLimits(cpuForgejo, memForgejo.strip(), cpuDind, memDind.strip(),
                cpuRunner, memRunner.strip(), cpuApp, memApp.strip(), cpuSvc, memSvc.strip());
        try {
            if (reset != null) {
                quotas.reset(slug);
            } else {
                quotas.apply(slug, wanted);
            }
            return "redirect:/?m=" + enc((reset != null ? "reset " : "updated ") + slug + "'s limits");
        } catch (RuntimeException e) {
            model.addAttribute("error", e.getMessage());
            return resourcesPage(slug, wanted, model);
        }
    }

    @PostMapping("/apps/{zone}/{name}/delete")
    public String stopApp(@PathVariable String zone, @PathVariable String name) {
        try {
            apps.undeploy(zone, name);
            return "redirect:/teams/" + enc(zone) + "?m=app+" + name + "+stopped";
        } catch (RuntimeException e) {
            return "redirect:/teams/" + enc(zone) + "?m=" + enc(e.getMessage());
        }
    }

    private static String enc(String s) {
        return java.net.URLEncoder.encode(s == null ? "" : s, java.nio.charset.StandardCharsets.UTF_8);
    }

    @GetMapping("/nodes/new")
    public String newNode(Model model) {
        model.addAttribute("sshPublicKey", sshKey.publicKeyText());
        return "node-form";
    }

    @PostMapping("/nodes")
    public String registerNode(@RequestParam String name,
                               @RequestParam String dockerHost,
                               @RequestParam double cpus,
                               @RequestParam double memGb,
                               @RequestParam(required = false, defaultValue = "") String labels,
                               @RequestParam(required = false, defaultValue = "") String edgeAddress,
                               Model model) {
        try {
            List<String> labelList = labels.isBlank() ? List.of() : List.of(labels.split("\\s*,\\s*"));
            nodes.register(name, dockerHost, cpus, memGb, labelList, edgeAddress);
            return "redirect:/nodes?m=node+" + name + "+registered";
        } catch (RuntimeException e) {
            model.addAttribute("error", e.getMessage());
            model.addAttribute("sshPublicKey", sshKey.publicKeyText());
            return "node-form";
        }
    }

    @GetMapping("/nodes/{name}/edit")
    public String editNode(@PathVariable String name, Model model) {
        model.addAttribute("node", nodes.get(name));
        return "node-edit";
    }

    @PostMapping("/nodes/{name}")
    public String updateNode(@PathVariable String name,
                             @RequestParam String dockerHost,
                             @RequestParam double cpus,
                             @RequestParam double memGb,
                             @RequestParam(required = false, defaultValue = "") String labels,
                             @RequestParam(required = false, defaultValue = "") String edgeAddress,
                             Model model) {
        try {
            List<String> labelList = labels.isBlank() ? List.of() : List.of(labels.split("\\s*,\\s*"));
            nodes.update(name, dockerHost, cpus, memGb, labelList, edgeAddress);
            return "redirect:/nodes?m=node+" + name + "+updated";
        } catch (RuntimeException e) {
            model.addAttribute("node", nodes.get(name));
            model.addAttribute("error", e.getMessage());
            return "node-edit";
        }
    }

    @PostMapping("/nodes/{name}/drain")
    public String drain(@PathVariable String name) {
        nodes.setState(name, Node.State.DRAINING);
        return "redirect:/nodes?m=" + name + "+draining";
    }

    @PostMapping("/nodes/{name}/undrain")
    public String undrain(@PathVariable String name) {
        nodes.setState(name, Node.State.ACTIVE);
        return "redirect:/nodes?m=" + name + "+active";
    }

    @PostMapping("/nodes/{name}/delete")
    public String delete(@PathVariable String name, Model model) {
        try {
            var kept = moves.keptOn(name);
            if (kept.isPresent()) {
                throw new IllegalStateException(name + " still holds the copy of " + kept.get()
                        + " from its last move — confirm that move first");
            }
            if (backups.usesNode(name)) {
                throw new IllegalStateException(name + " holds the backups — choose another place on the Backups page first");
            }
            nodes.remove(name);
            return "redirect:/nodes?m=" + name + "+removed";
        } catch (RuntimeException e) {
            return "redirect:/nodes?m=" + java.net.URLEncoder.encode(e.getMessage(),
                    java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    /** A node plus its current allocation, for the table. */
    public record NodeRow(Node node, double allocCpus, double allocMemGb, int zoneCount) {}
}
