create table if not exists team_task (
    id varchar(64) primary key,
    tenant_id varchar(64) not null references team_tenant(id),
    unit_id varchar(64) not null, project_id varchar(64) not null,
    parent_id varchar(64), meeting_id varchar(64), segment_id varchar(64),
    source_json text not null, source_type varchar(20) not null default 'manual',
    title varchar(240) not null, description text not null,
    creator varchar(64) not null, owner varchar(64) not null, reviewer varchar(64) not null,
    priority varchar(2) not null check(priority in ('P0','P1','P2','P3')),
    due_at timestamp with time zone, requested_due_at timestamp with time zone,
    criteria text not null, status varchar(40) not null,
    progress integer not null check(progress between 0 and 100),
    last_note text not null, version bigint not null,
    created_at timestamp with time zone not null, updated_at timestamp with time zone not null,
    unique(tenant_id, id),
    unique(tenant_id, meeting_id, segment_id),
    foreign key(tenant_id, meeting_id, segment_id) references team_meeting_segment(tenant_id,meeting_id,id),
    foreign key(tenant_id, parent_id) references team_task(tenant_id,id)
);
create index if not exists team_task_dept on team_task(tenant_id,unit_id,status,due_at);
create index if not exists team_task_project on team_task(tenant_id,project_id,status,due_at);
create index if not exists team_task_person on team_task(tenant_id,owner,status,updated_at);
create index if not exists team_task_creator on team_task(tenant_id,creator,status);
create index if not exists team_task_review on team_task(tenant_id,reviewer,status);
create index if not exists team_task_parent on team_task(tenant_id,parent_id);

create table if not exists team_collaborator (
    tenant_id varchar(64) not null, task_id varchar(64) not null, username varchar(64) not null,
    primary key(tenant_id, task_id, username),
    foreign key(tenant_id,task_id) references team_task(tenant_id,id)
);
create index if not exists team_lookup_collaborator on team_collaborator(tenant_id,username,task_id);
create table if not exists team_dependency (
    tenant_id varchar(64) not null, task_id varchar(64) not null, depends_on varchar(64) not null,
    primary key(tenant_id, task_id, depends_on),
    foreign key(tenant_id,task_id) references team_task(tenant_id,id),
    foreign key(tenant_id,depends_on) references team_task(tenant_id,id)
);
-- Immutable history by version. Business facts remain separate from the sanitized event envelope.
create table if not exists team_activity (
    tenant_id varchar(64) not null, task_id varchar(64) not null,
    version bigint not null, actor varchar(64) not null, action varchar(40) not null,
    created_at timestamp with time zone not null,
    from_status varchar(40) not null, to_status varchar(40) not null,
    reason text not null, note text not null, progress integer,
    next_step text not null, eta timestamp with time zone, owner varchar(64) not null,
    due_at timestamp with time zone, requested_due_at timestamp with time zone,
    primary key(tenant_id, task_id, version),
    foreign key(tenant_id,task_id) references team_task(tenant_id,id)
);
create table if not exists team_delivery (
    tenant_id varchar(64) not null, task_id varchar(64) not null, version bigint not null,
    evidence_url varchar(1800) not null, no_evidence_reason text not null,
    primary key(tenant_id,task_id,version),
    foreign key(tenant_id,task_id,version) references team_activity(tenant_id,task_id,version)
);

-- An explicit transfer of one version, never a grant to the underlying private project.
-- H2 PostgreSQL mode and PostgreSQL both support BYTEA. Nothing references the source file.
create table if not exists team_output_evidence (
    tenant_id varchar(64) not null, task_id varchar(64) not null, version bigint not null,
    file_name varchar(240) not null, file_format varchar(8) not null, output_version integer not null,
    size_bytes bigint not null check (size_bytes between 1 and 10485760),
    checksum varchar(72) not null, content bytea not null,
    primary key (tenant_id, task_id, version),
    foreign key (tenant_id, task_id, version) references team_delivery(tenant_id, task_id, version)
);
create table if not exists team_evidence_access (
    id varchar(64) primary key, tenant_id varchar(64) not null, task_id varchar(64) not null,
    version bigint not null, actor varchar(64) not null, created_at timestamp with time zone not null,
    foreign key (tenant_id, task_id, version) references team_output_evidence(tenant_id, task_id, version)
);
create index if not exists team_evidence_history on team_evidence_access(tenant_id,task_id,version,created_at);
