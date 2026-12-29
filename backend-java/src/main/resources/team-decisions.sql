-- Decision content is private to its current task scope. Generic events only hold routing metadata.
create table if not exists team_decision (
    tenant_id varchar(64) not null, id varchar(64) not null, task_id varchar(64) not null,
    requester varchar(64) not null, decider varchar(64) not null,
    question varchar(500) not null, options_json text not null, recommendation varchar(1000) not null,
    due_at timestamp with time zone not null,
    status varchar(20) not null check (status in ('PENDING','NEEDS_INFO','DECIDED','IN_REVIEW','CLOSED','CANCELLED')),
    choice integer check (choice between 0 and 5), reason varchar(2000) not null, result_note varchar(2000) not null,
    version integer not null check (version > 0),
    created_at timestamp with time zone not null, updated_at timestamp with time zone not null,
    primary key(tenant_id,id),
    foreign key(tenant_id,task_id) references team_task(tenant_id,id),
    foreign key(tenant_id,requester) references team_member(tenant_id,username),
    foreign key(tenant_id,decider) references team_member(tenant_id,username),
    check(requester <> decider)
);
create index if not exists team_decision_task on team_decision(tenant_id,task_id);
create index if not exists team_decision_inbox on team_decision(tenant_id,decider,status,due_at);
create index if not exists team_decision_requester on team_decision(tenant_id,requester,status,due_at);

-- Version 1 records the original parties. Later transfers never rewrite earlier decisions or reports.
create table if not exists team_decision_history (
    tenant_id varchar(64) not null, decision_id varchar(64) not null, version integer not null,
    actor varchar(64) not null, action varchar(24) not null, note varchar(2000) not null,
    choice integer check (choice between 0 and 5),
    requester varchar(64) not null, decider varchar(64) not null, status varchar(20) not null,
    created_at timestamp with time zone not null,
    primary key(tenant_id,decision_id,version),
    foreign key(tenant_id,decision_id) references team_decision(tenant_id,id),
    foreign key(tenant_id,actor) references team_member(tenant_id,username)
);

-- Tenant policy is additive to the service's own permissions and configuration.
-- One reservation per invocation. A rollback in the domain command must not erase it.
create table if not exists team_agent_policy (
    tenant_id varchar(64) not null references team_tenant(id),
    agent varchar(64) not null,
    enabled boolean not null, daily_limit integer not null check (daily_limit between 0 and 1000000),
    input_price numeric(14,6), output_price numeric(14,6),
    version integer not null, primary key(tenant_id,agent)
);
alter table team_tool_call add column if not exists policy_version integer;
alter table team_tool_call add column if not exists input_summary varchar(160);
alter table team_tool_call add column if not exists model_name varchar(160);
alter table team_tool_call add column if not exists model_hash varchar(64);
alter table team_tool_call add column if not exists input_tokens bigint;
alter table team_tool_call add column if not exists output_tokens bigint;
alter table team_tool_call add column if not exists cached_tokens bigint;
alter table team_tool_call add column if not exists input_price numeric(14,6);
alter table team_tool_call add column if not exists output_price numeric(14,6);
alter table team_tool_call add column if not exists estimated_cny numeric(24,10);
alter table team_tool_call add column if not exists finished_at timestamp with time zone;
create index if not exists team_agent_usage on team_tool_call(tenant_id,tool_name,created_at);
create index if not exists team_call_audit on team_tool_call(tenant_id,created_at,id);
create index if not exists team_event_audit on team_event(tenant_id,created_at,id);

-- A short-lived capability survives load balancing between the streaming request and MCP callbacks.
-- Contains server-side scope and evidence only, no conversation, raw gateway token or model credentials.
create table if not exists team_agent_context (
    run_id varchar(64) primary key, token_hash varchar(64) not null,
    tenant_id varchar(64) not null, username varchar(64) not null,
    access_hash varchar(64) not null, state_json text not null,
    expires_at timestamp with time zone not null,
    foreign key (tenant_id, username) references team_member(tenant_id,username) on delete cascade
);
create index if not exists team_agent_expiry on team_agent_context(expires_at);

-- Confirmations live outside the model run and can be handled by any Studio replica.
-- Keep the selected references, rule settings and fingerprint, never a question, title, transcript or device credential.
create table if not exists team_agent_meeting_turn (
    turn_key varchar(64) primary key, tenant_id varchar(64) not null, username varchar(64) not null,
    owner_hash varchar(64) not null, context_hash varchar(64) not null, intent varchar(16) not null,
    preview_id varchar(36) unique, snapshot_json text not null default '', state varchar(16) not null,
    binding_id varchar(64) not null default '', expires_at timestamp with time zone not null,
    foreign key (tenant_id,username) references team_member(tenant_id,username) on delete cascade
);
create index if not exists team_agent_meeting_expiry on team_agent_meeting_turn(expires_at);

-- Private delegated reads and approved commands. Never reassign an expired write lease.
create table if not exists team_agent_exchange (
    id varchar(36) primary key, tenant_id varchar(64) not null, username varchar(64) not null,
    provider varchar(16) not null, identity_hash varchar(64) not null, operation varchar(24) not null,
    state varchar(16) not null, lease varchar(36), payload text not null, result_json text not null default '',
    created_at timestamp with time zone not null, deadline timestamp with time zone not null,
    foreign key (tenant_id,username) references team_member(tenant_id,username) on delete cascade
);
create index if not exists team_agent_exchange_next on team_agent_exchange(tenant_id,provider,state,created_at);
create index if not exists team_agent_exchange_expiry on team_agent_exchange(deadline);

-- A revoked row retains its revision so an older tab cannot restore a previous grant.
create table if not exists team_agent_consent (
    tenant_id varchar(64) not null, username varchar(64) not null,
    revision varchar(36) not null, principal_hash varchar(64) not null,
    remembered boolean not null, grants_json text not null,
    updated_at timestamp with time zone not null,
    primary key (tenant_id,username),
    foreign key (tenant_id,username) references team_member(tenant_id,username) on delete cascade
);

-- Private operational metadata only. Payload and recipients stay out of the ledger.
create table if not exists team_agent_delivery (
    card_id varchar(64) primary key, tenant_id varchar(64) not null, username varchar(64) not null,
    member_version integer not null, session_version integer not null,
    source varchar(24) not null, operation varchar(24) not null, progress integer,
    job_id varchar(36) not null, fingerprint varchar(64) not null,
    created_at timestamp with time zone not null,
    foreign key (tenant_id,username) references team_member(tenant_id,username) on delete cascade
);
create index if not exists team_delivery_owner on team_agent_delivery(username,created_at,card_id);
create index if not exists team_delivery_match on team_agent_delivery(tenant_id,username,fingerprint,created_at);
create index if not exists team_delivery_expiry on team_agent_delivery(created_at);
alter table team_agent_exchange add column if not exists ack_hash varchar(64);
create index if not exists team_exchange_ack on team_agent_exchange(ack_hash);
create index if not exists team_exchange_lease on team_agent_exchange(lease);

-- A reviewed edition is a frozen extract. Its life cycle is independent of the
-- author's private drafts, files, chat, tool permissions and company identity.
create table if not exists team_flow_edition (
    id varchar(36) primary key, tenant_id varchar(64) not null, project_id varchar(64) not null,
    draft_id varchar(36) not null, draft_version integer not null, version integer not null,
    title varchar(100) not null, instructions text not null, author varchar(64) not null,
    state varchar(16) not null check(state in ('PENDING','PUBLISHED','SUPERSEDED','RETURNED','WITHDRAWN')),
    created_at timestamp with time zone not null, reviewer varchar(64), reviewed_at timestamp with time zone,
    feedback varchar(500) not null default '', uses bigint not null default 0, forks bigint not null default 0,
    foreign key (tenant_id,project_id) references team_project(tenant_id,id),
    unique(tenant_id,project_id,draft_id,version)
);
create index if not exists team_flow_library on team_flow_edition(tenant_id,project_id,state,created_at);
create index if not exists team_flow_author on team_flow_edition(tenant_id,author,created_at);

create table if not exists team_flow_draft (
    id varchar(36) primary key, username varchar(64) not null references user_account(username) on delete cascade,
    title varchar(100) not null, instructions text not null, version integer not null,
    origin varchar(36) references team_flow_edition(id), updated_at timestamp with time zone not null,
    deleted boolean not null default false
);
create index if not exists team_flow_mine on team_flow_draft(username,deleted,updated_at);

create index if not exists team_agent_exchange_desktop on team_agent_exchange(username,provider,state,created_at);
