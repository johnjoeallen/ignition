# Network diagram

How the self-hosted platform is reached from the internet: a public edge server shuttles TLS down a
WireGuard tunnel to the platform host on the home/office network. Real host names, IP addresses, domains
and keys are deliberately replaced with roles and placeholders (see [Key](#key)).

```mermaid
flowchart TB
    internet(("Internet<br/>clients"))

    subgraph edge["Internet edge server (single public IPv4)"]
        direction TB
        nginx["nginx stream<br/>SNI router on public :443<br/>(does not terminate TLS)"]
        apache["Apache<br/>loopback :443, public :80<br/>(unrelated existing sites)"]
        wgE["WireGuard wg0<br/>&lt;WG_EDGE_IP&gt;<br/>listens UDP &lt;WG_PORT&gt;"]
        misc["Mail and SSH<br/>(untouched)"]
        nginx -->|"any other SNI"| apache
        nginx -->|"SNI matches platform domain<br/>raw TLS, to &lt;WG_PLATFORM_IP&gt;:443"| wgE
    end

    subgraph platform["Platform host (current): router appliance, nftables forward policy DROP"]
        direction TB
        wgP["WireGuard wg0<br/>&lt;WG_PLATFORM_IP&gt;<br/>dials OUT to the edge"]
        fw{{"nftables forward allow-list<br/>wg0 and lan0 to docker bridges<br/>docker bridges to wan0 / wwan0"}}
        lan["lan0<br/>LAN clients<br/>(name overrides in hosts file)"]
        up["wan0 and wwan0<br/>outbound uplinks"]
        ts["Tailscale"]

        subgraph docker["Docker"]
            direction TB
            traefik["Traefik edge :80/:443<br/>routes by hostname<br/>TLS via ACME DNS-01"]
            ctl["Platform control plane<br/>+ PostgreSQL"]
            apps["Deployed apps<br/>(network traefik-public)"]
            subgraph zone["zone-&lt;slug&gt; stack, one per team (private network)"]
                forgejo["Forgejo<br/>git, CI, registry"]
                runner["Forgejo runner"]
                dind["docker:dind<br/>private build engine"]
                runner -->|"DOCKER_HOST"| dind
            end
        end

        wgP --> fw
        lan --> fw
        fw --> traefik
        traefik --> ctl
        traefik --> forgejo
        traefik --> apps
        docker -.->|"container egress"| up
    end

    subgraph legacy["Legacy host (previous platform host)"]
        old["Old platform stack<br/>left running but orphaned<br/>no WireGuard, not routed to"]
    end

    internet -->|"HTTPS :443"| nginx
    wgE <==>|"encrypted UDP tunnel<br/>platform host dials out,<br/>no inbound port on its router"| wgP
    legacy -. "former tunnel peer<br/>(WireGuard identity moved<br/>to the platform host)" .-> wgE

    classDef dead stroke-dasharray: 5 5,opacity:0.6
    class legacy,old dead
```

## How a request travels

1. A browser asks for a platform hostname. DNS points it at the edge server's public address.
2. nginx on the edge reads the **SNI** from the TLS handshake without decrypting anything. Names under the
   platform domain go into the tunnel; every other name goes to Apache on loopback, so the existing sites keep
   working unchanged.
3. The raw TLS stream crosses the WireGuard tunnel to the platform host. The platform host initiated the
   tunnel, so it needs no inbound port forwarded on its own router.
4. On the platform host the packet passes the nftables forward allow-list (the `wg0` rule), reaches Traefik, and
   is routed by hostname to the control plane, a team's Forgejo, or a deployed app.
5. TLS is terminated by Traefik on the platform host with a certificate it obtained itself, so the edge server
   never holds a key or sees plaintext.

LAN clients skip the edge entirely: they resolve platform names to the platform host's LAN address (hosts-file
overrides) and enter through `lan0`.

## Operational notes

- The platform host's **forward chain defaults to drop**. Three allow rules matter: `lan0` and `wg0` into the
  Docker bridges, and Docker bridges out to the uplinks. If the `wg0` rule is missing, traffic arriving through
  the edge silently black-holes while LAN access still works.
- **Reloading nftables flushes Docker's chains.** Restart Docker after any nftables change, or new networks
  fail to create.
- The WireGuard identity (key pair and tunnel address) was carried from the legacy host to the platform host, so
  the edge server's peer entry did not change.

## Key

| Placeholder | Meaning |
|---|---|
| `<WG_EDGE_IP>` | Tunnel address of the edge server |
| `<WG_PLATFORM_IP>` | Tunnel address of the platform host (same /24 as the edge) |
| `<WG_PORT>` | UDP port the edge server listens on for WireGuard |
| `<slug>` | A team's identifier; one `zone-<slug>` stack per team |
| Platform domain | The dedicated domain whose names are routed into the tunnel |
