-- Only hashes of the one-use code and personal device secret are stored.
create table if not exists team_device_code (
    tenant_id varchar(64) not null,
    username varchar(64) not null,
    token_hash varchar(64) not null unique,
    member_version integer not null,
    session_version integer not null,
    expires_at timestamp with time zone not null,
    primary key(tenant_id,username),
    foreign key(tenant_id,username) references team_member(tenant_id,username)
);
create table if not exists team_device (
    id varchar(36) primary key,
    tenant_id varchar(64) not null,
    username varchar(64) not null,
    member_version integer not null,
    session_version integer not null,
    device_name varchar(60) not null,
    secret_hash varchar(64) not null,
    capabilities text not null,
    targets text not null,
    state varchar(16) not null check(state in ('PENDING','ACTIVE','REVOKED')),
    created_at timestamp with time zone not null,
    last_seen timestamp with time zone,
    expires_at timestamp with time zone not null,
    foreign key(tenant_id,username) references team_member(tenant_id,username)
);
-- Never infer CLI access from LIST/IMPORT/SEND. A folder connector can advertise the same capabilities.
-- Unused codes from before this migration must be regenerated. Existing approved grants retain their identity.
alter table team_device_code add column if not exists meeting_source varchar(8) default 'UNKNOWN' not null
    check (meeting_source in ('CLI','EXPORT','UNKNOWN'));
alter table team_device add column if not exists meeting_source varchar(8) default 'UNKNOWN' not null
    check (meeting_source in ('CLI','EXPORT','UNKNOWN'));
-- Existing clients poll manually. A clean stop clears the mode but keeps the last contact time.
alter table team_device add column if not exists runtime_mode varchar(8) default 'MANUAL'
    check (runtime_mode in ('MANUAL','LOGIN'));
-- Last update phase and last confirmed activation. No credentials, URLs or installer output.
alter table team_device add column if not exists update_status text;
-- One short-lived user request per device. The id is a deduplication token, never an installer or a command.
alter table team_device add column if not exists update_check_supported boolean default false not null;
alter table team_device add column if not exists update_check_id varchar(36);
alter table team_device add column if not exists update_check_at timestamp with time zone;
create index if not exists team_device_owner on team_device(tenant_id,username,state);
create table if not exists team_device_job (
    id varchar(36) primary key,
    device_id varchar(36) not null references team_device(id),
    kind varchar(12) not null check(kind in ('LIST','IMPORT','SEND')),
    state varchar(16) not null check(state in ('QUEUED','RUNNING','CANCELLED','UNCERTAIN','SUCCEEDED','FAILED','EXPIRED')),
    payload text not null,
    source_hash varchar(64),
    project_id varchar(64) not null,
    unit_id varchar(64) not null,
    project_version integer not null,
    listing text not null default '[]',
    send_target varchar(40) not null,
    receipt varchar(128) not null default '',
    result_hash varchar(64) not null default '',
    meeting_id varchar(64) not null default '',
    attempts integer not null default 0,
    lease varchar(36) not null default '',
    lease_until timestamp with time zone,
    created_at timestamp with time zone not null,
    expires_at timestamp with time zone not null
);
-- Pending and successful imports reserve a stable meeting occurrence across the same owner's paired devices.
create unique index if not exists team_device_source on team_device_job(source_hash);
create index if not exists team_device_queue on team_device_job(device_id,state,created_at);
create index if not exists team_device_expiry on team_device_job(state,expires_at);

-- A binding belongs to one personal grant. Keep only a digest of the external
-- key and the selected meeting's label, never a copy of the list or transcript.
create table if not exists team_device_binding (
    id varchar(36) primary key,
    tenant_id varchar(64) not null,
    device_id varchar(36) not null,
    binding_scope varchar(12) not null check(binding_scope in ('OCCURRENCE','SERIES')),
    source_hash varchar(64) not null,
    project_id varchar(64) not null,
    unit_id varchar(64) not null,
    title varchar(200) not null,
    held_at timestamp with time zone not null,
    created_at timestamp with time zone not null,
    unique(device_id,source_hash),
    foreign key(device_id) references team_device(id),
    foreign key(tenant_id,project_id) references team_project(tenant_id,id)
);

-- Automation is a separate, versioned consent on one CLI series. Old bindings remain manual.
alter table team_device_binding add column if not exists auto_enabled boolean default false not null;
alter table team_device_binding add column if not exists auto_version integer default 0 not null;
alter table team_device_binding add column if not exists auto_model boolean default false not null;
alter table team_device_binding add column if not exists auto_assign boolean default false not null;
alter table team_device_binding add column if not exists auto_days integer default 7 not null;
alter table team_device_binding add column if not exists auto_criteria varchar(240) default '反馈跟进结果，提交交付物或说明处理结论' not null;
alter table team_device_binding add column if not exists auto_since timestamp with time zone;
alter table team_device_binding add column if not exists last_check timestamp with time zone;
alter table team_device_binding add column if not exists last_job varchar(36);

-- Only the currently issued scan may advance a binding's private history cursor.
alter table team_device_binding add column if not exists auto_recover boolean default false not null;
alter table team_device_binding add column if not exists scan_id varchar(36);
alter table team_device_binding add column if not exists scan_day date;
alter table team_device_binding add column if not exists scan_ok timestamp with time zone;
alter table team_device_binding add column if not exists scan_failed timestamp with time zone;
alter table team_device_binding add column if not exists history_done date;
alter table team_device_binding add column if not exists history_round date;

-- Keep the user's cancellation and bounded retries separate from ordinary manual deduplication.
alter table team_device_job add column if not exists series_binding varchar(36);
alter table team_device_job add column if not exists series_version integer default 0 not null;
alter table team_device_job add column if not exists auto_source varchar(64);
alter table team_device_job add column if not exists auto_result varchar(16);
create index if not exists team_device_import_meeting on team_device_job(meeting_id,kind,state);
alter table team_device_job add column if not exists assigned integer default 0 not null;
-- A redacted, occurrence-level receipt survives cleanup of the private import payload.
alter table team_device_job add column if not exists auto_held_at timestamp with time zone;
alter table team_device_job add column if not exists auto_review varchar(16);
alter table team_device_job add column if not exists auto_pending integer;
create index if not exists team_series_history on team_device_job(series_binding,created_at);
create index if not exists team_series_attempt on team_device_job(auto_source,created_at);
create index if not exists team_series_binding_jobs on team_device_job(series_binding,state);

-- Null browser_hash marks a pre-unification device, with its original grants.
alter table team_device add column if not exists browser_hash varchar(64);
alter table team_device add column if not exists browser_enabled boolean default false not null;
alter table team_device add column if not exists meeting_enabled boolean default true not null;
alter table team_device add column if not exists send_enabled boolean default true not null;
alter table team_device add column if not exists grant_version integer default 0 not null;
create unique index if not exists team_browser_credential on team_device(browser_hash);
create index if not exists team_browser_owner on team_device(username,browser_enabled);

-- Only an observation of an existing personal delegation. No WeTask credential or project grant.
create table if not exists team_wetask_account (
    device_id varchar(36) primary key references team_device(id) on delete cascade,
    tenant_id varchar(64) not null, employee_hash varchar(64) not null,
    state varchar(20) not null check (state in ('CHECKING','CONNECTED','LOGIN_REQUIRED','MISMATCH','UNAVAILABLE')),
    requested_at timestamp with time zone not null, expires_at timestamp with time zone not null,
    lease_id varchar(36) unique, lease_until timestamp with time zone
);
create index if not exists team_wetask_checks on team_wetask_account(tenant_id,state,requested_at);

-- Explicit, owner-private approvals. Each entry pins its device and grant generation.
-- Retain the catalog generation when empty so a stale tab cannot restore an old grant.
create table if not exists team_crew_catalog (
    tenant_id varchar(64) not null,
    username varchar(64) not null,
    generation bigint not null,
    systems_json text not null,
    primary key (tenant_id,username),
    foreign key (tenant_id,username) references team_member(tenant_id,username) on delete cascade
);

-- Only intent fingerprints, fixed categories and bounded action fingerprints. No page or task content.
create table if not exists team_crew_skill (
    id varchar(36) primary key,
    tenant_id varchar(64) not null,
    username varchar(64) not null,
    signature varchar(64) not null,
    label varchar(16) not null,
    routes_json text not null,
    successes integer not null,
    updated_at timestamp with time zone not null,
    unique (tenant_id,username,signature),
    foreign key (tenant_id,username) references team_crew_catalog(tenant_id,username) on delete cascade
);

-- Voluntary, versioned comparisons on accepted team tasks. No drafts, ratings or free text.
create table if not exists team_impact_sample (
    tenant_id varchar(64) not null, task_id varchar(64) not null,
    owner_id varchar(64) not null, version integer not null check (version > 0),
    workflow varchar(24), manual_minutes integer, assisted_minutes integer, changes varchar(16),
    sampled_at timestamp with time zone not null,
    primary key(tenant_id,task_id),
    foreign key(tenant_id,task_id) references team_task(tenant_id,id) on delete cascade,
    check (manual_minutes between 1 and 10080),
    check (assisted_minutes between 0 and 10080)
);
alter table team_impact_sample add column if not exists edition_id varchar(36) references team_flow_edition(id);
create index if not exists team_impact_recent on team_impact_sample(tenant_id,sampled_at);
create index if not exists team_impact_submissions on team_event(tenant_id,kind,action,created_at);

-- Completion timestamps are committed with the work itself. Null on upgrade means no retroactive push.
alter table assistant_crew_run add column if not exists notice_ready_at timestamp with time zone;
create index if not exists idx_crew_notice_ready on assistant_crew_run(owner_id,notice_ready_at);
alter table assistant_canvas_review add column if not exists answered_at timestamp with time zone;

-- One explicit grant per paired computer, independent of its meeting and browser grants.
-- Do not store bodies, titles, names, source URLs or device credentials in the delivery journal.
create table if not exists team_desktop_notice (
    device_id varchar(36) primary key references team_device(id) on delete cascade,
    revision integer not null default 0,
    enabled_since timestamp with time zone,
    last_poll_at timestamp with time zone not null,
    last_test_at timestamp with time zone,
    last_receipt_at timestamp with time zone,
    last_kind varchar(8) check (last_kind in ('TEST','WORK')),
    last_outcome varchar(8) check (last_outcome in ('SHOWN','FAILED'))
);
create table if not exists team_desktop_delivery (
    id varchar(36) primary key,
    device_id varchar(36) not null references team_desktop_notice(device_id) on delete cascade,
    kind varchar(8) not null check (kind in ('TEAM','DRAFT','AI','REVIEW','TEST','OFFICE')),
    lease_id varchar(36),
    due_at timestamp with time zone not null,
    attempts integer not null default 0,
    state varchar(8) not null check (state in ('READY','LEASED','SHOWN','FAILED','STALE')),
    expires_at timestamp with time zone not null
);
create index if not exists idx_desktop_delivery_due on team_desktop_delivery(device_id,state,due_at);
create index if not exists idx_desktop_delivery_expiry on team_desktop_delivery(expires_at);
create table if not exists team_desktop_notice_item (
    device_id varchar(36) not null,
    kind varchar(8) not null,
    source_id varchar(64) not null,
    delivery_id varchar(36) not null references team_desktop_delivery(id) on delete cascade,
    primary key(device_id,kind,source_id)
);
create index if not exists idx_desktop_delivery_items on team_desktop_notice_item(delivery_id);

-- Personal-only computers have no tenant and no team membership. The existing composite
-- FK still covers every organization device. Account and session remain mandatory.
-- Attach the constraint with the new column before allowing a NULL tenant. This is
-- safe to replay with existing devices in both H2 and PostgreSQL.
alter table team_device add column if not exists personal_owner varchar(64) references user_account(username)
    check ((tenant_id is null and personal_owner is not null and personal_owner=username and member_version=0)
        or (tenant_id is not null and personal_owner is null));
alter table team_device alter column tenant_id drop not null;
create table if not exists personal_device_code (
    username varchar(64) primary key references user_account(username) on delete cascade,
    token_hash varchar(64) not null unique,
    session_version integer not null,
    expires_at timestamp with time zone not null,
    meeting_source varchar(8) not null check (meeting_source in ('CLI','EXPORT'))
);
-- Separate from the organization event stream. Keep only operation identifiers and request digests.
create table if not exists personal_device_event (
    username varchar(64) not null references user_account(username) on delete cascade,
    request_id varchar(128) not null,
    request_hash varchar(64) not null,
    action varchar(48) not null,
    device_id varchar(36) not null references team_device(id),
    aggregate_id varchar(36) not null,
    created_at timestamp with time zone not null default current_timestamp,
    primary key (username,request_id)
);

-- Private web destinations may be learned before the first organization invitation.
-- Separate storage prevents an enrollment or a revoked team grant from changing scopes.
create table if not exists personal_crew_catalog (
    tenant_id varchar(64) not null check (tenant_id='personal'),
    username varchar(64) not null references user_account(username) on delete cascade,
    generation bigint not null,
    systems_json text not null,
    primary key (tenant_id,username)
);
create table if not exists personal_crew_skill (
    id varchar(36) primary key,
    tenant_id varchar(64) not null,
    username varchar(64) not null,
    signature varchar(64) not null,
    label varchar(16) not null,
    routes_json text not null,
    successes integer not null,
    updated_at timestamp with time zone not null,
    unique (tenant_id,username,signature),
    foreign key (tenant_id,username) references personal_crew_catalog(tenant_id,username) on delete cascade
);

create table if not exists personal_browser_call (
    id varchar(36) primary key,
    username varchar(64) not null references user_account(username) on delete cascade,
    operation varchar(32) not null,
    outcome varchar(16) not null,
    elapsed_ms bigint not null default 0,
    created_at timestamp with time zone not null default current_timestamp,
    finished_at timestamp with time zone,
    model_name varchar(160),
    model_hash varchar(64),
    input_tokens bigint,
    output_tokens bigint,
    cached_tokens bigint
);

-- A computer authenticates an employee. A job/recurring consent authenticates a
-- business context. Pin existing rows BEFORE detaching their device from the
-- old organization. Each backfill is restartable and never reassigns new work.
alter table team_device_job add column if not exists work_scope varchar(64);
alter table team_device_job add column if not exists member_version integer;
update team_device_job set
    work_scope=(select coalesce(d.tenant_id,'personal') from team_device d where d.id=team_device_job.device_id),
    member_version=(select d.member_version from team_device d where d.id=team_device_job.device_id)
    where work_scope is null;
alter table team_device_job alter column work_scope set not null;
alter table team_device_job alter column member_version set not null;
create index if not exists idx_device_context_jobs on team_device_job(work_scope,device_id,member_version,created_at);

-- source_hash used to be globally unique per computer. New keys include the
-- organization. match_hash is the original digest expected by installed helpers.
alter table team_device_binding add column if not exists match_hash varchar(64);
alter table team_device_binding add column if not exists member_version integer;
update team_device_binding set match_hash=source_hash,
    member_version=(select d.member_version from team_device d where d.id=team_device_binding.device_id)
    where match_hash is null;
alter table team_device_binding alter column match_hash set not null;
alter table team_device_binding alter column member_version set not null;
create unique index if not exists idx_device_context_binding on team_device_binding(tenant_id,device_id,match_hash);

-- Only the unified helper has explicit global capability grants. Never expand a
-- retired unscoped client's implicit authority, nor revive a stale membership.
update team_device set personal_owner=username,tenant_id=null,member_version=0
where tenant_id is not null and browser_hash is not null and state in ('ACTIVE','PENDING')
and expires_at>current_timestamp and exists (
    select 1 from team_member m join user_account a on a.username=m.username
    where m.tenant_id=team_device.tenant_id and m.username=team_device.username
    and m.enabled=true and m.version=team_device.member_version
    and a.enabled=true and a.session_version=team_device.session_version
);
create index if not exists idx_device_account on team_device(username,session_version,state);

-- A WeTask check is short-lived, per employee AND organization. Pre-upgrade
-- status observations expire in the old table and are never reused elsewhere.
create table if not exists team_wetask_device_account (
    device_id varchar(36) not null references team_device(id) on delete cascade,
    tenant_id varchar(64) not null,
    member_version integer not null,
    employee_hash varchar(64) not null,
    state varchar(20) not null check (state in ('CHECKING','CONNECTED','LOGIN_REQUIRED','MISMATCH','UNAVAILABLE')),
    requested_at timestamp with time zone not null,
    expires_at timestamp with time zone not null,
    lease_id varchar(36) unique,
    lease_until timestamp with time zone,
    primary key(tenant_id,device_id)
);
create index if not exists team_wetask_device_checks on team_wetask_device_account(tenant_id,state,requested_at);

-- Employee delegation belongs to the authenticated Studio account. Only an
-- expiring identity observation is stored here, never MCP credentials/data.
create table if not exists team_wetask_identity_check (
    username varchar(64) primary key references user_account(username) on delete cascade,
    route varchar(64) not null, member_version integer not null,
    session_version integer not null, employee_hash varchar(64) not null,
    state varchar(20) not null check (state in ('CHECKING','CONNECTED','LOGIN_REQUIRED','MISMATCH','UNAVAILABLE')),
    requested_at timestamp with time zone not null, expires_at timestamp with time zone not null,
    lease_id varchar(36) unique, lease_until timestamp with time zone
);
create index if not exists idx_wetask_identity_checks on team_wetask_identity_check(route,state,requested_at);
create index if not exists idx_wetask_identity_expiry on team_wetask_identity_check(expires_at);
