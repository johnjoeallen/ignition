package net.dublinux.ignition.proxy;

import org.springframework.data.jpa.repository.JpaRepository;

/** Routes live in the {@code proxy_route} table. */
public interface ProxyRouteRepository extends JpaRepository<ProxyRoute, String> {
}
