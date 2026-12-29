-- Sign-ins and refused attempts, kept for 30 days (LoginAudit prunes them).
CREATE TABLE login_event (
    id         UUID PRIMARY KEY,
    at         TIMESTAMPTZ NOT NULL,
    email      TEXT,
    method     TEXT NOT NULL,
    success    BOOLEAN NOT NULL,
    reason     TEXT,
    ip         TEXT,
    user_agent TEXT
);
CREATE INDEX login_event_at ON login_event (at);
CREATE INDEX login_event_email ON login_event (lower(email), at);
