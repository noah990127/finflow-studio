-- Only trusted provider mappings enter this table, never passwords or bearer tokens.
create table if not exists auth_enterprise_identity (
    username varchar(64) primary key references user_account(username),
    subject_hash varchar(43) not null unique,
    active boolean not null
);
create table if not exists auth_oidc_challenge (
    digest varchar(43) primary key,
    expires_at timestamp with time zone not null
);
create index if not exists idx_auth_oidc_expiry on auth_oidc_challenge(expires_at);
