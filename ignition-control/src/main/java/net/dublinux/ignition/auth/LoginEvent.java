package net.dublinux.ignition.auth;

import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** One sign-in, or one refused attempt. The email is as typed, so it need not belong to any account. */
@Entity
@Table(name = "login_event")
public class LoginEvent {

    @Id
    private UUID id = UUID.randomUUID();

    @Column(nullable = false)
    private Instant at = Instant.now();

    private String email;

    @Column(nullable = false)
    private String method;

    @Column(nullable = false)
    private boolean success;

    private String reason;

    private String ip;

    @Column(name = "user_agent")
    private String userAgent;

    protected LoginEvent() {
    }

    LoginEvent(String email, String method, boolean success, String reason, String ip, String userAgent) {
        this.email = email;
        this.method = method;
        this.success = success;
        this.reason = reason;
        this.ip = ip;
        this.userAgent = userAgent;
    }

    public Instant getAt() { return at; }
    public String getEmail() { return email; }
    public String getMethod() { return method; }
    public boolean isSuccess() { return success; }
    public String getReason() { return reason; }
    public String getIp() { return ip; }
    public String getUserAgent() { return userAgent; }
}
