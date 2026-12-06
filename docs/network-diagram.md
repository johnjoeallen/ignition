# Network diagram

The canonical Ignition setup: one **controller** that runs no zones, and **nodes** that run them. The controller is
the only machine that accepts inbound traffic and the only place TLS terminates. It reaches the nodes over
**WireGuard**; the nodes have no inbound from outside. Here two nodes each run one team's stack (a *zone*).

All host names, addresses, domains and teams are made up (see [Key](#key)).

```mermaid
flowchart TB
    dev(("Developers and<br/>app visitors<br/>(browser, git, docker)"))
    dns["DNS<br/>*.ignition.example → 203.0.113.10<br/>(pre-registered once, any depth)"]

    subgraph controller["Controller: ctl-ember (203.0.113.10) — runs no zones, the only inbound machine"]
        direction TB
        edge["Traefik edge :443 / :80<br/>terminates TLS<br/>wildcard certs via ACME DNS-01"]
        sso["SSO gateway (forward-auth)<br/>browser traffic → corp OIDC<br/>git / docker push bypass (token)"]
        ctl["ignition-control<br/>console, provisioning, deploys<br/>+ PostgreSQL"]
        wgC["WireGuard wg0<br/>10.77.0.1"]
        edge --> sso
        sso -->|"ignition.example"| ctl
        sso -->|"zone hosts"| wgC
        ctl -.->|"docker CLI over ssh<br/>via wg0"| wgC
    end

    subgraph nodeA["Node: node-aspen (no inbound)"]
        direction TB
        wgA["WireGuard wg0<br/>10.77.0.11"]
        tA["Traefik (internal-only)<br/>plain HTTP :80, routes by Host<br/>trusts only the controller"]
        dockA["Docker daemon<br/>driven by ignition-control over ssh"]
        wtA["Watchtower<br/>auto-pulls new app images"]
        subgraph zoneFox["zone-team-fox (private network, one compose project)"]
            direction TB
            fgA["Forgejo<br/>git, CI, registry<br/>git.team-fox.ignition.example"]
            rnA["Forgejo runner"]
            dnA["docker:dind<br/>private build sandbox"]
            rnA -->|"DOCKER_HOST"| dnA
        end
        subgraph appsA["Deployed apps (compose project app-team-fox-<name>, traefik-public)"]
            direction TB
            webA["web service<br/>*.apps.team-fox.ignition.example<br/>*.dev.team-fox.ignition.example"]
            dbA["DB / cache sidecars<br/>private app network, no router"]
            webA --> dbA
        end
        wgA --> tA
        tA --> fgA
        tA --> webA
        fgA -.->|"image pull"| webA
        wtA -.->|"polls registry"| webA
    end

    subgraph nodeB["Node: node-birch (no inbound)"]
        direction TB
        wgB["WireGuard wg0<br/>10.77.0.12"]
        tB["Traefik (internal-only)<br/>plain HTTP :80, routes by Host<br/>trusts only the controller"]
        dockB["Docker daemon<br/>driven by ignition-control over ssh"]
        wtB["Watchtower<br/>auto-pulls new app images"]
        subgraph zoneOwl["zone-team-owl (private network, one compose project)"]
            direction TB
            fgB["Forgejo<br/>git, CI, registry<br/>git.team-owl.ignition.example"]
            rnB["Forgejo runner"]
            dnB["docker:dind<br/>private build sandbox"]
            rnB -->|"DOCKER_HOST"| dnB
        end
        subgraph appsB["Deployed apps (compose project app-team-owl-<name>, traefik-public)"]
            direction TB
            webB["web service<br/>*.apps.team-owl.ignition.example<br/>*.dev.team-owl.ignition.example"]
            dbB["DB / cache sidecars<br/>private app network, no router"]
            webB --> dbB
        end
        wgB --> tB
        tB --> fgB
        tB --> webB
        fgB -.->|"image pull"| webB
        wtB -.->|"polls registry"| webB
    end

    dev -->|"1. resolve"| dns
    dev ==>|"2. HTTPS :443"| edge
    wgC <==>|"3. encrypted UDP tunnel<br/>nodes dial in, no inbound port"| wgA
    wgC <==>|"3. encrypted UDP tunnel"| wgB
    ctl -.->|"4. docker compose ... (ssh over wg0)"| dockA
    ctl -.->|"4. docker compose ... (ssh over wg0)"| dockB
```

## How a request travels

1. A browser asks for a platform hostname (the console, `git.<slug>…`, or an app). The wildcard DNS record points
   every name, at any depth, at the controller. Provisioning a zone adds no DNS.
2. The Traefik edge on the controller terminates TLS with a wildcard certificate for the apex plus each zone's
   subtree. It is the only place certificates live.
3. For browser traffic the SSO gateway checks the session and redirects to the corporate identity provider if
   needed. `git push` and `docker push` can't do OIDC, so they bypass the gateway and authenticate to Forgejo with
   a personal access token.
4. Requests for the bare apex go to `ignition-control` on the controller. Requests for a zone's names are
   reverse-proxied over WireGuard, as plain HTTP, to the node running that zone.
5. On the node, an internal-only Traefik makes the last hop by `Host` to the zone's Forgejo or to a deployed app.

Nodes only ever *answer*: no inbound ports, no public address, so a node can sit behind NAT. `ignition-control`
also drives each node's Docker daemon over the same tunnel (SSH) to provision zones and deploy apps.

## Operational notes

- **The controller is the blast radius.** It holds every token, terminates all TLS and drives every node's Docker
  daemon, so lock down its host accordingly.
- **Behind the edge everything is plain HTTP.** The WireGuard link is the security boundary;
  never expose a node's Traefik directly.
- **Zones are isolated from each other by Docker networks** (`zone-<slug>`, one `docker:dind` per zone), but
  deployed apps share one flat `traefik-public` network on their node — a known gap.
- See [exposure](exposure.md) for DNS, certificates and SSO in detail.

## Key

| Placeholder | Meaning |
|---|---|
| `ignition.example` | The base domain Ignition is hosted on (`BASE_DOMAIN`) |
| `ctl-ember`, `203.0.113.10` | The controller and its address (documentation range) |
| `node-aspen`, `node-birch` | Nodes, each running one team's zone |
| `10.77.0.0/24` | The WireGuard network between the controller and its nodes |
| `team-fox`, `team-owl` | Example team slugs; one `zone-<slug>` stack per team |
