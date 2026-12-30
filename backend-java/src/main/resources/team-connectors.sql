-- Outbound business data is rebuilt from the source and checked against a confirmed digest at claim.
-- No raw transcript, email body, credentials or identity directory is copied into the queue.
create table if not exists team_connector_job (
    tenant_id varchar(64) not null references team_tenant(id),
    id varchar(64) not null, provider varchar(16) not null check(provider in ('outlook','wetask')),
    object_id varchar(64) not null, object_version bigint not null,
    attempt integer not null, fingerprint varchar(64) not null, actor varchar(64) not null,
    employee_id varchar(256) not null, project_key varchar(256) not null,
    state varchar(16) not null check(state in ('QUEUED','LEASED','UNCERTAIN','SENT','FAILED','CANCELLED')),
    lease_id varchar(64), lease_until timestamp with time zone,
    external_id varchar(160), created_at timestamp with time zone not null, updated_at timestamp with time zone not null,
    primary key (tenant_id,id), unique(tenant_id,provider,object_id,attempt),
    foreign key (tenant_id,actor) references team_member(tenant_id,username)
);
create index if not exists team_connector_pending on team_connector_job(tenant_id,provider,state,created_at,id);
create index if not exists team_connector_expiry on team_connector_job(tenant_id,provider,state,lease_until);
create table if not exists team_connector_link (
    tenant_id varchar(64) not null, task_id varchar(64) not null, external_id varchar(160) not null,
    employee_id varchar(256) not null, project_key varchar(256) not null,
    linked_at timestamp with time zone not null,
    primary key(tenant_id,task_id), unique(tenant_id,external_id),
    foreign key (tenant_id,task_id) references team_task(tenant_id,id)
);
create table if not exists team_connector_history (
    id varchar(64) primary key, tenant_id varchar(64) not null, job_id varchar(64) not null,
    action varchar(24) not null, outcome varchar(16) not null, created_at timestamp with time zone not null,
    foreign key(tenant_id,job_id) references team_connector_job(tenant_id,id)
);
create index if not exists team_connector_by_job on team_connector_history(tenant_id,job_id,created_at);

-- Clearing a selection releases the target while retaining the version for older browser tabs.
create table if not exists team_wetask_binding (
    tenant_id varchar(64) not null, project_id varchar(64) not null, project_key varchar(256),
    version bigint not null check (version > 0),
    primary key(tenant_id,project_id), unique(tenant_id,project_key),
    foreign key(tenant_id,project_id) references team_project(tenant_id,id)
);

-- One host, one exact scope. A new rule never authorizes historical imports.
create table if not exists team_host_rule (
    tenant_id varchar(64) not null, host varchar(64) not null, unit_id varchar(64) not null,
    project_id varchar(64) not null, enabled boolean not null, due_days integer not null check(due_days between 1 and 30),
    employee_hash varchar(64) not null, criteria varchar(240) not null, version integer not null, updated_at timestamp with time zone not null,
    primary key(tenant_id,host,unit_id,project_id),
    foreign key(tenant_id,host) references team_member(tenant_id,username)
);

-- An administrator nominates a speaker for one host and one project. The host opts in separately.
create table if not exists team_speaker_grant (
    tenant_id varchar(64) not null, project_id varchar(64) not null, unit_id varchar(64) not null,
    host varchar(64) not null, speaker varchar(64) not null, issuer varchar(64) not null,
    binding_hash varchar(64) not null, state varchar(12) not null check(state in ('PENDING','ACTIVE','REVOKED')),
    valid_from timestamp with time zone not null, expires_at timestamp with time zone not null, version integer not null,
    primary key(tenant_id,project_id,host,speaker),
    foreign key(tenant_id,project_id) references team_project(tenant_id,id),
    foreign key(tenant_id,speaker) references team_member(tenant_id,username),
    foreign key(tenant_id,host) references team_member(tenant_id,username),
    foreign key(tenant_id,issuer) references team_member(tenant_id,username)
);

-- Single short-lived, read-only personal directory request per employee and tenant.
create table if not exists team_wetask_project_read (
    id varchar(36) primary key, tenant_id varchar(64) not null, username varchar(64) not null,
    member_version integer not null, session_version integer not null, employee_hash varchar(64) not null,
    state varchar(20) not null, requested_at timestamp with time zone not null,
    expires_at timestamp with time zone not null, lease_id varchar(36) unique, lease_until timestamp with time zone,
    items text not null, unique(tenant_id,username),
    foreign key(tenant_id,username) references team_member(tenant_id,username) on delete cascade
);
create index if not exists team_wetask_reads on team_wetask_project_read(tenant_id,state,requested_at);
create index if not exists team_wetask_reads_expiry on team_wetask_project_read(expires_at);

-- Only an authenticated WeTask receipt can advance a managed project's revision.
alter table team_wetask_binding add column if not exists remote_version bigint;
alter table team_wetask_binding add column if not exists removed boolean not null default false;
-- Both detached and remotely deleted mappings are inactive (removed) for older consumers.
alter table team_wetask_binding add column if not exists detached boolean not null default false;
create table if not exists team_wetask_work (
    id varchar(36) primary key, tenant_id varchar(64) not null references team_tenant(id),
    actor varchar(64) not null, identity_hash varchar(64) not null, operation varchar(16) not null,
    target varchar(64) not null, project_key varchar(256) not null, local_version bigint not null,
    payload text not null, state varchar(16) not null, created_at timestamp with time zone not null,
    lease_id varchar(36) unique, lease_until timestamp with time zone, remote_version bigint,
    finished_at timestamp with time zone
);
alter table team_wetask_work add column if not exists approved_revision bigint;
alter table team_wetask_work add column if not exists file_hashes varchar(260);
create index if not exists team_wetask_work_pending on team_wetask_work(tenant_id,state,created_at);
create index if not exists team_wetask_work_target on team_wetask_work(tenant_id,target,local_version);

-- NULL preserves version-pinned manual approvals. Automatic jobs also pin both employee identities.
alter table team_connector_job add column if not exists workspace_identity varchar(64);
alter table team_connector_job add column if not exists attachment_sha256 varchar(64);

-- Private, short-lived personal WeTask snapshots. Never materialize external tasks as team assignments.
-- Each pull stages pages under a unique lease. A completed snapshot becomes visible atomically.
create table if not exists team_wetask_todo_read (
    id varchar(36) primary key, tenant_id varchar(64) not null, username varchar(64) not null,
    member_version integer not null, session_version bigint not null, employee_hash varchar(64) not null,
    state varchar(24) not null, requested_at timestamp with time zone not null, expires_at timestamp with time zone not null,
    lease_id varchar(36) unique, lease_until timestamp with time zone, next_page integer not null default 1,
    visible_id varchar(36), synced_at timestamp with time zone, unique(tenant_id,username),
    foreign key(tenant_id,username) references team_member(tenant_id,username) on delete cascade
);
-- Site-wide reads do not imply team membership. Preserve the original team FK.
-- Install the ownership constraint before allowing an unscoped row, even on restart.
alter table team_wetask_todo_read add column if not exists personal_owner varchar(64)
    references user_account(username) on delete cascade
    check ((tenant_id is null and personal_owner is not null and personal_owner=username and member_version=0)
        or (tenant_id is not null and personal_owner is null));
alter table team_wetask_todo_read alter column tenant_id drop not null;
create unique index if not exists idx_wetask_personal_reader on team_wetask_todo_read(personal_owner);
create index if not exists team_wetask_todo_due on team_wetask_todo_read(tenant_id,state,requested_at);
create index if not exists team_wetask_todo_expiry on team_wetask_todo_read(expires_at);
create table if not exists team_wetask_todo_item (
    read_id varchar(36) not null references team_wetask_todo_read(id) on delete cascade,
    batch_id varchar(36) not null, external_id varchar(160) not null, project_key varchar(256) not null,
    project_name varchar(160) not null, title varchar(240) not null, status varchar(64) not null,
    priority varchar(32) not null, progress integer check(progress between 0 and 100), due_at timestamp with time zone,
    primary key(read_id,batch_id,project_key,external_id)
);
create index if not exists team_wetask_todo_sort on team_wetask_todo_item(read_id,batch_id,due_at);

-- Old read-only adapters supply no version and no permitted actions.
alter table team_wetask_todo_item add column if not exists source_version bigint not null default 0;
alter table team_wetask_todo_item add column if not exists description text not null default '';
alter table team_wetask_todo_item add column if not exists permitted_actions varchar(80) not null default '';

-- Independent WeTask actions are private to the originating employee. No team task, project or
-- approval is created. Keep the receipt beyond inbox refreshes, purge content after handoff.
create table if not exists team_wetask_personal_action (
    id varchar(36) primary key, tenant_id varchar(64) not null references team_tenant(id),
    actor varchar(64) not null, identity_hash varchar(64) not null, employee_id varchar(256) not null,
    request_id varchar(100) not null, request_hash varchar(64) not null,
    project_key varchar(256) not null, external_id varchar(160) not null, source_version bigint not null,
    operation varchar(16) not null, progress integer, note text,
    file_name varchar(240), media_type varchar(160), size_bytes integer, checksum varchar(64),
    state varchar(16) not null, remote_version bigint, lease_id varchar(36) unique,
    due_at timestamp with time zone not null, created_at timestamp with time zone not null,
    updated_at timestamp with time zone not null, unique(tenant_id,actor,request_id)
);
create index if not exists team_personal_action_work on team_wetask_personal_action(tenant_id,state,due_at);
create index if not exists team_personal_action_expiry on team_wetask_personal_action(state,due_at);
create index if not exists team_personal_action_target on team_wetask_personal_action(tenant_id,actor,project_key,external_id,created_at);
create table if not exists team_wetask_personal_part (
    job_id varchar(36) not null references team_wetask_personal_action(id) on delete cascade,
    part_start integer not null, content bytea not null, primary key(job_id,part_start)
);

-- Opt-in is scoped to one employee, organization, membership and login generation.
create table if not exists team_wetask_auto_policy (
    tenant_id varchar(64) not null, actor varchar(64) not null, identity_hash varchar(64) not null,
    enabled boolean not null, due_at timestamp with time zone not null default current_timestamp,
    updated_at timestamp with time zone not null default current_timestamp,
    primary key (tenant_id,actor),
    foreign key (tenant_id,actor) references team_member(tenant_id,username) on delete cascade
);
create index if not exists wetask_auto_poll on team_wetask_auto_policy(enabled,due_at);

-- One assignment per employee and original ticket. Progress revisions never create new runs.
create table if not exists team_wetask_auto_job (
    id varchar(36) primary key, tenant_id varchar(64) not null, actor varchar(64) not null,
    employee_hash varchar(64) not null, identity_hash varchar(64) not null,
    project_key varchar(256) not null, external_id varchar(160) not null,
    source_version bigint not null, requirements_hash varchar(64) not null,
    state varchar(16) not null, reason varchar(256) not null default '',
    member_id varchar(64), member_version integer, member_name varchar(64),
    session_id varchar(64), run_id varchar(64), submission_id varchar(36),
    lease_id varchar(36), attempts integer not null default 0,
    due_at timestamp with time zone not null default current_timestamp,
    created_at timestamp with time zone not null default current_timestamp,
    updated_at timestamp with time zone not null default current_timestamp,
    unique(tenant_id,actor,employee_hash,project_key,external_id),
    foreign key (tenant_id,actor) references team_wetask_auto_policy(tenant_id,actor) on delete cascade
);
create index if not exists wetask_auto_due on team_wetask_auto_job(state,due_at);
create index if not exists wetask_auto_daily on team_wetask_auto_job(tenant_id,actor,created_at);
create index if not exists wetask_auto_submission on team_wetask_auto_job(submission_id);
alter table team_wetask_todo_item add column if not exists requirements_hash varchar(64);
alter table team_wetask_personal_action add column if not exists automation_id varchar(36);
create index if not exists wetask_personal_automatic on team_wetask_personal_action(automation_id,operation,state);

-- Existing automatic assignments never inherit access to an additional data source.
alter table team_wetask_auto_policy add column if not exists grant_version bigint not null default 0;
alter table team_wetask_auto_policy add column if not exists tools varchar(64) not null default '';
alter table team_wetask_auto_policy add column if not exists browser_url varchar(1024) not null default '';
alter table team_wetask_auto_job add column if not exists output_format varchar(8) not null default 'docx';
alter table team_wetask_auto_job add column if not exists output_formats varchar(32) not null default '';
alter table team_wetask_auto_job add column if not exists browser_dispatched boolean not null default false;
alter table team_wetask_auto_job add column if not exists planned_tools varchar(64) not null default '';
alter table team_wetask_auto_job add column if not exists retryable boolean not null default false;
-- Short-lived query and minimized extracts. No browser address, password or full mailbox is copied into this table.
create table if not exists team_wetask_material (
    id varchar(36) primary key, job_id varchar(36) not null references team_wetask_auto_job(id) on delete cascade,
    tenant_id varchar(64) not null, kind varchar(12) not null, state varchar(16) not null,
    keyword varchar(80) not null, excerpt text not null default '', proof varchar(256) not null default '',
    lease_id varchar(36) unique, lease_until timestamp with time zone,
    expires_at timestamp with time zone not null, unique(job_id,kind)
);
alter table team_wetask_material add column if not exists memory_manifest text not null default '';
create index if not exists wetask_material_take on team_wetask_material(tenant_id,kind,state,expires_at);
create index if not exists wetask_material_expire on team_wetask_material(expires_at);

-- A multi-file submit uses one personal action and a separate lease protocol. Keep only the
-- ordered SHA-256 list for reconciliation when transient names and file chunks are purged.
alter table team_wetask_personal_action add column if not exists file_hashes varchar(259);
-- A successful or unresolved bundle reserves its immutable crew run across subsequent source revisions.
alter table team_wetask_personal_action add column if not exists reviewed_run_id varchar(64);
create unique index if not exists wetask_one_submission_per_crew_run on team_wetask_personal_action(reviewed_run_id);
create table if not exists team_wetask_personal_file (
    job_id varchar(36) not null references team_wetask_personal_action(id) on delete cascade,
    file_index integer not null check(file_index between 0 and 3), file_name varchar(240) not null,
    media_type varchar(160) not null, size_bytes integer not null check(size_bytes between 1 and 20971520),
    checksum varchar(64) not null, primary key(job_id,file_index), unique(job_id,media_type)
);
create table if not exists team_wetask_personal_file_part (
    job_id varchar(36) not null, file_index integer not null, part_start integer not null, content bytea not null,
    primary key(job_id,file_index,part_start),
    foreign key(job_id,file_index) references team_wetask_personal_file(job_id,file_index) on delete cascade
);

create index if not exists wetask_material_desktop on team_wetask_material(kind,state,expires_at,job_id);
create index if not exists wetask_auto_desktop on team_wetask_auto_job(actor,state,id);
