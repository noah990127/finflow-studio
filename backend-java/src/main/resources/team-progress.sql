-- The adapter can replay an acknowledged event even after later updates.
-- Store the digest, not another copy of notes or delivery links.
create table if not exists team_wetask_event (
    tenant_id varchar(64) not null,
    event_id varchar(160) not null,
    task_id varchar(64) not null,
    payload_hash varchar(64) not null,
    source_version bigint not null check (source_version > 0),
    task_version bigint not null,
    action varchar(40) not null,
    applied boolean not null,
    received_at timestamp with time zone not null,
    primary key(tenant_id,event_id),
    foreign key(tenant_id,task_id) references team_connector_link(tenant_id,task_id),
    foreign key(tenant_id,task_id,task_version) references team_activity(tenant_id,task_id,version)
);
create index if not exists team_wetask_latest on team_wetask_event(tenant_id,task_id,applied,source_version);
