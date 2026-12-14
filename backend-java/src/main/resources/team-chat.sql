-- A replaceable, short-lived delivery envelope for a single signed-in account.
-- It has no task relationship, history, or TeamOps notification.
create table if not exists team_chat_transfer (
    tenant_id varchar(64) not null,
    username varchar(64) not null,
    employee_id varchar(256) not null,
    transfer_id varchar(36) not null unique,
    public_key bytea not null,
    expires_at timestamp with time zone not null,
    wrapped_key bytea, iv bytea, ciphertext bytea,
    primary key (tenant_id, username),
    foreign key (tenant_id, username) references team_member(tenant_id, username),
    check ((wrapped_key is null and iv is null and ciphertext is null) or
           (wrapped_key is not null and octet_length(wrapped_key)=256 and
            iv is not null and octet_length(iv)=12 and
            ciphertext is not null and octet_length(ciphertext) between 17 and 8208))
);
create index if not exists team_chat_expiry on team_chat_transfer(expires_at);

-- A pairing request can only be redeemed once by the same mapped project manager.
create table if not exists team_chat_pair (
    tenant_id varchar(64) not null,
    project_id varchar(64) not null,
    username varchar(64) not null,
    employee_id varchar(256) not null,
    label varchar(80) not null,
    code_hash varchar(64) not null,
    expires_at timestamp with time zone not null,
    primary key(tenant_id,project_id,username),
    unique(tenant_id,code_hash),
    foreign key(tenant_id,project_id) references team_project(tenant_id,id),
    foreign key(tenant_id,username) references team_member(tenant_id,username)
);
create index if not exists team_chat_pair_expiry on team_chat_pair(expires_at);

-- The external group identifier is never stored. Re-pairing generates a new binding UUID.
create table if not exists team_chat_group (
    id varchar(36) primary key,
    tenant_id varchar(64) not null,
    project_id varchar(64) not null,
    label varchar(80) not null,
    group_hash varchar(64) not null,
    linked_by varchar(64) not null,
    linked_at timestamp with time zone not null,
    unique(tenant_id,group_hash),
    unique(tenant_id,project_id,label),
    foreign key(tenant_id,project_id) references team_project(tenant_id,id),
    foreign key(tenant_id,linked_by) references team_member(tenant_id,username)
);
create index if not exists team_chat_group_project on team_chat_group(tenant_id,project_id);
alter table team_chat_transfer add column if not exists binding_id varchar(36)
    references team_chat_group(id) on delete cascade;
create index if not exists team_chat_binding on team_chat_transfer(binding_id);
