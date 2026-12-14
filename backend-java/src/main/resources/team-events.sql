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
