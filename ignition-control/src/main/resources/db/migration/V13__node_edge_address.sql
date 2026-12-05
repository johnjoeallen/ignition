-- A node reached over a private link (WireGuard) is routed to by the controller's
-- edge Traefik, which proxies plain HTTP to http://<edge_address>:80 (the node's
-- internal-only Traefik). Null = the node's Traefik is itself the edge (the local
-- node: it terminates TLS and reads container labels directly).
alter table node add column edge_address text;
