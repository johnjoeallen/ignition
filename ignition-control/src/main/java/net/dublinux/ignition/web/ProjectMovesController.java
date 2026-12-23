package net.dublinux.ignition.web;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import net.dublinux.ignition.move.ProjectMoveService;
import net.dublinux.ignition.zone.Zone;
import net.dublinux.ignition.zone.ZoneRepository;
import net.dublinux.ignition.zone.ZoneService;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

/** Moving an app between teams. Platform admin only: the catch-all rule in {@code SecurityConfig} covers it. */
@Controller
public class ProjectMovesController {

    private final ProjectMoveService moves;
    private final ZoneRepository zones;
    private final ZoneService zoneService;

    public ProjectMovesController(ProjectMoveService moves, ZoneRepository zones, ZoneService zoneService) {
        this.moves = moves;
        this.zones = zones;
        this.zoneService = zoneService;
    }

    /** Choosing a source team lists its apps; choosing all three shows what would happen, changing nothing. */
    @GetMapping("/project-moves")
    public String page(@RequestParam(defaultValue = "") String from, @RequestParam(defaultValue = "") String to,
                       @RequestParam(defaultValue = "") String app, Model model) {
        var teams = zones.findAll().stream().map(Zone::slug).sorted().toList();
        model.addAttribute("teams", teams);
        model.addAttribute("from", from);
        model.addAttribute("to", to);
        model.addAttribute("app", app);
        if (teams.contains(from)) {
            try {
                model.addAttribute("repos", zoneService.repos(from).stream().map(ZoneService.RepoView::name).sorted().toList());
                if (teams.contains(to) && !app.isBlank()) {
                    model.addAttribute("preflight", moves.preflight(from, to, app));
                }
            } catch (RuntimeException e) {
                model.addAttribute("error", e.getMessage());
            }
        }
        model.addAttribute("moves", moves.recent());
        model.addAttribute("busy", moves.busy());
        return "project-moves";
    }

    @PostMapping("/project-moves")
    public String start(@RequestParam String from, @RequestParam String to, @RequestParam String app) {
        return act(() -> moves.start(from, to, app), "moving " + app + " to " + to);
    }

    @PostMapping("/project-moves/{id}/revert")
    public String revert(@PathVariable UUID id, @RequestParam(defaultValue = "") String name) {
        return act(() -> moves.revert(id, name), "reverting");
    }

    @PostMapping("/project-moves/{id}/confirm")
    public String confirm(@PathVariable UUID id, @RequestParam(defaultValue = "") String name,
                          @RequestParam(defaultValue = "false") boolean discard) {
        return act(() -> moves.confirm(id, name, discard), "deleting the old copy");
    }

    private static String act(Runnable work, String done) {
        String msg;
        try {
            work.run();
            msg = done;
        } catch (RuntimeException e) {
            msg = e.getMessage();
        }
        return "redirect:/project-moves?m=" + URLEncoder.encode(msg, StandardCharsets.UTF_8);
    }
}
