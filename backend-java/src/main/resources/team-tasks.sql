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
-- Index zero stays in the existing table. Extra copies share its ACL, delivery version and lifetime.
create table if not exists team_output_evidence_file (
    tenant_id varchar(64) not null, task_id varchar(64) not null, version bigint not null,
    file_index integer not null check (file_index between 1 and 3),
    file_name varchar(240) not null, file_format varchar(8) not null, output_version integer not null,
    size_bytes bigint not null check (size_bytes between 1 and 10485760),
    checksum varchar(72) not null, content bytea not null,
    primary key (tenant_id, task_id, version, file_index),
    foreign key (tenant_id,task_id,version) references team_output_evidence(tenant_id,task_id,version) on delete cascade
);
create table if not exists team_evidence_access (
    id varchar(64) primary key, tenant_id varchar(64) not null, task_id varchar(64) not null,
    version bigint not null, actor varchar(64) not null, created_at timestamp with time zone not null,
    foreign key (tenant_id, task_id, version) references team_output_evidence(tenant_id, task_id, version)
);
alter table team_evidence_access add column if not exists file_index integer not null default 0;
create index if not exists team_evidence_history on team_evidence_access(tenant_id,task_id,version,created_at);

-- A transfer request does not take work out of circulation or hide its blocker.
alter table team_task add column if not exists transfer_pending boolean not null default false;

-- Only the account holder sees the reason for unavailability. Explicit review
-- delegation never grants task visibility. Each party's membership must remain current.
create table if not exists team_availability (
    tenant_id varchar(64) not null, username varchar(64) not null, version bigint not null,
    state varchar(16) not null check(state in ('AVAILABLE','LEAVE','BUSY')),
    starts_at timestamp with time zone, ends_at timestamp with time zone,
    deputy varchar(64) not null, unit_id varchar(64) not null, project_id varchar(64) not null,
    member_version integer not null, deputy_version integer not null, project_version integer not null,
    primary key(tenant_id,username),
    foreign key(tenant_id,username) references team_member(tenant_id,username)
);
-- An older grant with no account-version snapshot is invalid until explicitly renewed.
alter table team_availability add column if not exists grantor_session integer not null default -1;
alter table team_availability add column if not exists deputy_session integer not null default -1;
create index if not exists team_deputy_window on team_availability(tenant_id,deputy,ends_at);

alter table team_task add column if not exists planned_start_at timestamp with time zone;
alter table team_task add column if not exists source_id varchar(128) not null default '';
-- Retain the criteria that were actually reviewed, without exposing old drafts in member activity feeds.
alter table team_activity add column if not exists planned_start_at timestamp with time zone;
alter table team_activity add column if not exists criteria text;

-- Opt-in, per employee and project. This permission only prepares private drafts.
create table if not exists team_draft_policy (
    tenant_id varchar(64) not null, actor varchar(64) not null, project_id varchar(64) not null,
    revision bigint not null, enabled boolean not null, scope_hash varchar(72) not null,
    primary key(tenant_id,actor,project_id),
    foreign key(tenant_id,actor) references team_member(tenant_id,username),
    foreign key(tenant_id,project_id) references team_project(tenant_id,id)
);
create table if not exists team_draft_job (
    id varchar(64) primary key, tenant_id varchar(64) not null, actor varchar(64) not null,
    project_id varchar(64) not null, task_id varchar(64) not null, task_version bigint not null,
    revision bigint not null, state varchar(12) not null, reason varchar(200) not null,
    created_at timestamp with time zone not null, due_at timestamp with time zone not null,
    started_at timestamp with time zone, run_id varchar(64) unique, lease_id varchar(64),
    unique(tenant_id,actor,task_id),
    foreign key(tenant_id,actor,project_id) references team_draft_policy(tenant_id,actor,project_id),
    foreign key(tenant_id,task_id) references team_task(tenant_id,id)
);
create index if not exists idx_team_draft_scan on team_draft_job(state,due_at);
create index if not exists idx_team_draft_actor on team_draft_job(actor,started_at);

-- Only the employee who created a private draft can revisit its source task.
-- A link does not grant access. No title, prompt, draft or output is copied here.
create table if not exists team_task_draft_link (
    session_id varchar(64) primary key references assistant_session(id) on delete cascade,
    actor varchar(64) not null,
    project_id varchar(64) not null references project(id),
    tenant_id varchar(64) not null,
    task_id varchar(64) not null,
    foreign key (tenant_id,task_id) references team_task(tenant_id,id) on delete cascade
);
create index if not exists idx_team_task_draft_origin on team_task_draft_link(tenant_id,task_id);
