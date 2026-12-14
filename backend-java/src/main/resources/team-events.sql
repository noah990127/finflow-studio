-- One successful command, one event. No account FK for the scheduler actor.
create table if not exists team_event (
    id varchar(64) primary key,
    tenant_id varchar(64) not null references team_tenant(id),
    actor varchar(64) not null,
    kind varchar(40) not null,
    aggregate_id varchar(128) not null,
    action varchar(64) not null,
    details text not null,
    request_id varchar(128) not null,
    request_hash varchar(64) not null,
    schema_version integer not null default 1,
    created_at timestamp with time zone not null,
    unique(tenant_id, id),
    unique(tenant_id, actor, request_id)
);
create index if not exists team_event_history on team_event(tenant_id, kind, aggregate_id, created_at);

create table if not exists team_notice (
    id varchar(64) primary key,
    tenant_id varchar(64) not null,
    event_id varchar(64) not null,
    recipient varchar(64) not null,
    created_at timestamp with time zone not null,
    read_at timestamp with time zone,
    unique(tenant_id, id),
    unique(tenant_id, event_id, recipient),
    foreign key(tenant_id, event_id) references team_event(tenant_id, id)
);
create index if not exists team_inbox on team_notice(tenant_id, recipient, created_at);

create table if not exists team_tool_call (
    id varchar(64) primary key,
    tenant_id varchar(64) not null references team_tenant(id),
    actor varchar(64) not null, tool_name varchar(64) not null,
    outcome varchar(32) not null, elapsed_ms bigint not null,
    created_at timestamp with time zone not null
);
create index if not exists team_calls_by_actor on team_tool_call(tenant_id,actor,created_at);

-- Recording work is private until the associated draft has been published.
-- Each checkpoint commits its PCM cursor and accumulated text in the same row.
create table if not exists team_transcription (
    id varchar(64) primary key,
    tenant_id varchar(64) not null references team_tenant(id),
    owner varchar(64) not null, unit_id varchar(64) not null, project_id varchar(64) not null,
    state varchar(16) not null check (state in ('UPLOADING','QUEUED','RUNNING','RETRY','PAUSED','PURGE','DONE')),
    payload text not null, file_location text not null,
    created_at timestamp with time zone not null, expires_at timestamp with time zone not null,
    available_at timestamp with time zone not null, lease_id varchar(64) not null,
    attempt integer not null, cursor_samples bigint not null, final_block boolean not null,
    fragments text not null
);
create index if not exists team_transcription_queue on team_transcription(state,available_at);
create index if not exists team_transcription_owner on team_transcription(tenant_id,owner,created_at);
create index if not exists team_transcription_retention on team_transcription(expires_at);
