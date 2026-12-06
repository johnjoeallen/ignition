# Network diagram

How traffic reaches the Ignition platform as it is actually deployed: a small public **relay** forwards TLS
untouched down a **WireGuard** tunnel to the **controller** (`ctl-ember`), which is the only place TLS terminates. The
controller also runs zones itself, and reverse-proxies by hostname to a second, remote **node** (`node-birch`) that
has no inbound from outside. Every team's stack (a *zone*) runs on one of the two.

All host names, the domain, addresses and teams are made up (see [Key](#key)).

```mermaid
flowchart TB
    dev(("Developers and<br/>app visitors<br/>(browser, git, docker)"))
    dns["DNS<br/>*.ignition.example → 203.0.113.10<br/>(pre-registered once, any depth)"]

    subgraph relay["Public relay: relay-hub (203.0.113.10)"]
        direction TB
        sni["nginx SNI proxy :443<br/>TCP passthrough, no TLS here"]
        wgR["WireGuard wg0<br/>10.44.0.1"]
        sni --> wgR
    end

    subgraph ctlnode["Controller + node: ctl-ember (LAN 10.0.0.1) — behind NAT, no public address"]
        direction TB
        wgI["WireGuard wg0<br/>10.44.0.11"]
        tI["Traefik :80 / :443 on 10.44.0.11<br/>terminates TLS, wildcard certs via ACME DNS-01<br/>routes by Host"]
        ctl["ignition-control :8790<br/>console, provisioning, deploys<br/>+ ignition-postgres"]
        subgraph zoneFox["zone-team-fox (private network)"]
            direction TB
            fgI["Forgejo<br/>git, CI, registry<br/>git.team-fox.ignition.example"]
            rnI["Forgejo runner"]
            dnI["docker:dind<br/>private build sandbox"]
            rnI -->|"DOCKER_HOST"| dnI
        end
        appsI["Deployed apps (traefik-public)<br/>app-team-fox-…<br/>*.apps.team-fox.ignition.example"]
        wgI --> tI
        tI -->|"ignition.example"| ctl
        tI --> fgI
        tI --> appsI
        ctl -.->|"local docker socket"| zoneFox
    end

    subgraph remnode["Remote node: node-birch (LAN 10.0.0.138) — no inbound from outside"]
        direction TB
        tS["Traefik (internal-only)<br/>plain HTTP :80, routes by Host<br/>trusts only ctl-ember"]
        subgraph zoneOwl["zone-team-owl (private network)"]
            direction TB
            fgS["Forgejo + runner + dind<br/>git.team-owl.ignition.example"]
        end
        appsS["Deployed apps<br/>*.apps.team-owl.ignition.example"]
        dockS["Docker daemon<br/>(driven over ssh)"]
        tS --> fgS
        tS --> appsS
    end

    dev -->|"1. resolve"| dns
    dev ==>|"2. HTTPS :443"| sni
    wgR <==>|"3. encrypted UDP tunnel<br/>ctl-ember dials out, keepalive"| wgI
    tI ==>|"4. plain HTTP :80<br/>zones on node-birch (Host header kept)"| tS
    ctl -.->|"ssh ign-mgr@node-birch<br/>docker compose ..."| dockS
```

## How a request travels

1. A browser asks for a platform hostname (the console, `git.<slug>…`, or an app). The wildcard DNS record points
   every name, at any depth, at the relay. Provisioning a zone adds no DNS.
2. The relay's nginx reads the TLS server name (SNI) and passes the connection through, still encrypted, down the
   WireGuard tunnel to `ctl-ember`. It holds no certificate.
3. Traefik on `ctl-ember` terminates TLS with a wildcard certificate for the apex plus each zone's subtree (the only
   place certificates live) and routes by `Host`.
4. The bare apex goes to `ignition-control` on `ctl-ember`. A zone that lives on `ctl-ember` goes straight to its Forgejo or
   app container.
5. A zone that lives on `node-birch` is reverse-proxied from `ctl-ember` over plain HTTP to `node-birch`'s internal-only
   Traefik, which makes the last hop by `Host` to the zone's Forgejo or app container.

`node-birch` only ever *answers*: its Traefik is bound to the LAN and trusts only `ctl-ember`. `ignition-control` also
drives its Docker daemon over SSH to provision zones and deploy apps there; `ctl-ember`'s own zones use the local
Docker socket. `node-birch` can later move onto the tunnel (`10.44.0.12`) without touching any zone — see
[adding a node](adding-a-node.md#upgrading-a-lan-node-to-wireguard-no-rebuild).

## Operational notes

- **The controller is the blast radius.** It holds every token, terminates all TLS and drives every node's Docker
  daemon, so lock down its host accordingly.
- **Behind `ctl-ember`'s Traefik everything is plain HTTP.** The private link to `node-birch` is the security boundary;
  never expose a node's Traefik directly.
- **Zones are isolated from each other by Docker networks** (`zone-<slug>`, one `docker:dind` per zone), but
  deployed apps share one flat `traefik-public` network on their node — a known gap.
- See [exposure](exposure.md) for DNS, certificates and SSO in detail.

## Key

| Placeholder | Meaning |
|---|---|
| `ignition.example` | The base domain Ignition is hosted on (`BASE_DOMAIN`) |
| `relay-hub`, `203.0.113.10` | The public relay and its address (documentation range) |
| `ctl-ember`, `10.0.0.1` | The controller, which is also a node; LAN address |
| `node-birch`, `10.0.0.138` | The remote node; LAN address |
| `10.44.0.0/24` | The WireGuard network between the relay and `ctl-ember` |
| `team-fox`, `team-owl` | Example team slugs; one `zone-<slug>` stack per team |
