package net.dublinux.ignition.web;

import java.nio.charset.StandardCharsets;
import java.net.URLEncoder;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

import net.dublinux.ignition.proxy.ProxyRoute;
import net.dublinux.ignition.proxy.ProxyRouteService;

/**
 * Published routes — any host:port at {@code <name>.proxy.<BASE_DOMAIN>}, no team behind
 * them. Platform admin only: the catch-all rule in {@code SecurityConfig} covers {@code /routes/**}.
 */
@Controller
public class ProxyRoutesController {

    private final ProxyRouteService routes;

    public ProxyRoutesController(ProxyRouteService routes) {
        this.routes = routes;
    }

    @GetMapping("/routes")
    public String list(Model model) {
        var all = routes.list();
        model.addAttribute("routes", all);
        model.addAttribute("baseDomain", routes.baseDomain());
        model.addAttribute("checks", routes.check(all));
        model.addAttribute("hostOf", (java.util.function.Function<String, String>) routes::publicHost);
        return "routes";
    }

    @GetMapping("/routes/{name}/logs")
    public String logs(@PathVariable String name, Model model) {
        var r = routes.find(name);
        if (r.isEmpty()) {
            return redirect("no such route: " + name);
        }
        model.addAttribute("route", r.get());
        model.addAttribute("host", routes.publicHost(name));
        model.addAttribute("check", routes.check(java.util.List.of(r.get())).get(name));
        model.addAttribute("events", routes.events(name));
        model.addAttribute("edge", routes.edgeLog(name));
        return "route-logs";
    }

    @PostMapping("/routes")
    public String create(@RequestParam String name, @RequestParam String target,
                         @RequestParam(defaultValue = "IP_ALLOWLIST") ProxyRoute.Access access,
                         @RequestParam(required = false) String allowCidrs,
                         @RequestParam(required = false) String basicUser,
                         @RequestParam(required = false) String basicPassword,
                         @RequestParam(defaultValue = "false") boolean passHostHeader,
                         @RequestParam(defaultValue = "false") boolean insecureTls,
                         @RequestParam(required = false) String description) {
        try {
            ProxyRoute r = routes.create(new ProxyRouteService.Request(name, target, passHostHeader, insecureTls,
                    access, allowCidrs, basicUser, basicPassword, description));
            return redirect("published https://" + routes.publicHost(r.name()));
        } catch (RuntimeException e) {
            return redirect(e.getMessage());
        }
    }

    @PostMapping("/routes/{name}/delete")
    public String delete(@PathVariable String name) {
        routes.delete(name);
        return redirect("removed " + name);
    }

    private static String redirect(String msg) {
        return "redirect:/routes?m=" + URLEncoder.encode(msg, StandardCharsets.UTF_8);
    }
}
