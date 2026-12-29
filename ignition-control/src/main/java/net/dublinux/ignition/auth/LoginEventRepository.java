package net.dublinux.ignition.auth;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.transaction.annotation.Transactional;

public interface LoginEventRepository extends JpaRepository<LoginEvent, UUID> {

    /** Newest first. An empty {@code email} matches everyone; otherwise it matches any part of the address. */
    @Query("""
            select e from LoginEvent e
            where e.at >= :since and (:email = '' or lower(e.email) like concat('%', lower(:email), '%'))
              and (:failedOnly = false or e.success = false)
            order by e.at desc""")
    List<LoginEvent> search(Instant since, String email, boolean failedOnly, Pageable page);

    List<LoginEvent> findByEmailIgnoreCaseAndAtAfterOrderByAtDesc(String email, Instant since, Pageable page);

    @Modifying
    @Transactional
    @Query("delete from LoginEvent e where e.at < :before")
    int deleteOlderThan(Instant before);
}
