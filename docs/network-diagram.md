# Network diagram

How traffic reaches the Ignition platform as it is actually deployed: a small public **relay** forwards TLS
untouched down a **WireGuard** tunnel to the **controller** (`iris`), which is the only place TLS terminates. The
controller also runs zones itself, and reverse-proxies by hostname to a second, remote **node** (`spitfire`) that
has no inbound from outside. Every team's stack (a *zone*) runs on one of the two.

Host names other than `iris` and `spitfire`, the domain, addresses and teams are made up (see [Key](#key)).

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

    subgraph iris["Controller + node: iris (LAN 10.0.0.1) — behind NAT, no public address"]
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

    subgraph spitfire["Remote node: spitfire (LAN 10.0.0.138) — no inbound from outside"]
        direction TB
        tS["Traefik (internal-only)<br/>plain HTTP :80, routes by Host<br/>trusts only iris"]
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
    wgR <==>|"3. encrypted UDP tunnel<br/>iris dials out, keepalive"| wgI
    tI ==>|"4. plain HTTP :80<br/>zones on spitfire (Host header kept)"| tS
    ctl -.->|"ssh ign-mgr@spitfire<br/>docker compose ..."| dockS
```

## How a request travels

1. A browser asks for a platform hostname (the console, `git.<slug>…`, or an app). The wildcard DNS record points
   every name, at any depth, at the relay. Provisioning a zone adds no DNS.
2. The relay's nginx reads the TLS server name (SNI) and passes the connection through, still encrypted, down the
   WireGuard tunnel to `iris`. It holds no certificate.
3. Traefik on `iris` terminates TLS with a wildcard certificate for the apex plus each zone's subtree (the only
   place certificates live) and routes by `Host`.
4. The bare apex goes to `ignition-control` on `iris`. A zone that lives on `iris` goes straight to its Forgejo or
   app container.
5. A zone that lives on `spitfire` is reverse-proxied from `iris` over plain HTTP to `spitfire`'s internal-only
   Traefik, which makes the last hop by `Host` to the zone's Forgejo or app container.

`spitfire` only ever *answers*: its Traefik is bound to the LAN and trusts only `iris`. `ignition-control` also
drives its Docker daemon over SSH to provision zones and deploy apps there; `iris`'s own zones use the local
Docker socket. `spitfire` can later move onto the tunnel (`10.44.0.12`) without touching any zone — see
[adding a node](adding-a-node.md#upgrading-a-lan-node-to-wireguard-no-rebuild).

## Operational notes

- **The controller is the blast radius.** It holds every token, terminates all TLS and drives every node's Docker
  daemon, so lock down its host accordingly.
- **Behind `iris`'s Traefik everything is plain HTTP.** The private link to `spitfire` is the security boundary;
  never expose a node's Traefik directly.
- **Zones are isolated from each other by Docker networks** (`zone-<slug>`, one `docker:dind` per zone), but
  deployed apps share one flat `traefik-public` network on their node — a known gap.
- See [exposure](exposure.md) for DNS, certificates and SSO in detail.

## Key

| Placeholder | Meaning |
|---|---|
| `ignition.example` | The base domain Ignition is hosted on (`BASE_DOMAIN`) |
| `relay-hub`, `203.0.113.10` | The public relay and its address (documentation range) |
| `iris`, `10.0.0.1` | The controller, which is also a node; LAN address |
| `spitfire`, `10.0.0.138` | The remote node; LAN address |
| `10.44.0.0/24` | The WireGuard network between the relay and `iris` |
| `team-fox`, `team-owl` | Example team slugs; one `zone-<slug>` stack per team |
