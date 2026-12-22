-- Passkeys (WebAuthn). These two tables are the ones Spring Security's JDBC repositories read and write, with their
-- column names: user_entities holds one row per account that has registered a passkey (the name is the account's email),
-- user_credentials one row per passkey. An account with enough passkeys cannot sign in with its password (PasskeyService).
create table user_entities (
    id           varchar(1000) primary key,
    name         varchar(320)  not null,
    display_name varchar(320)
);
create unique index user_entities_name_lower on user_entities (lower(name));

create table user_credentials (
    credential_id                varchar(1000) primary key,
    user_entity_user_id          varchar(1000) not null references user_entities (id) on delete cascade,
    public_key                   bytea         not null,
    signature_count              bigint,
    uv_initialized               boolean,
    backup_eligible              boolean       not null,
    authenticator_transports     varchar(1000),
    public_key_credential_type   varchar(100),
    backup_state                 boolean       not null,
    attestation_object           bytea,
    attestation_client_data_json bytea,
    created                      timestamp,
    last_used                    timestamp,
    label                        varchar(1000) not null
);
create index user_credentials_entity on user_credentials (user_entity_user_id);
