-- Legacy collaboration tables are deliberately left untouched for administrator-led archival.

create table if not exists project (
    id varchar(64) primary key,
    name varchar(200) not null,
    description varchar(2000) not null default '',
    status varchar(32) not null,
    deleted boolean not null default false,
    created_at timestamp with time zone not null,
    updated_at timestamp with time zone not null
);

alter table project add column if not exists owner_id varchar(64) not null default 'default';
-- Existing projects, including user-created namesakes, retain their original scope.
alter table project add column if not exists personal_space boolean not null default false;
create index if not exists idx_project_owner on project(owner_id, updated_at);

create table if not exists assistant_session (
    id varchar(64) primary key,
    project_id varchar(64) not null,
    default_user_id varchar(64) not null default 'default_user',
    title varchar(300) not null,
    summary varchar(4000) not null default '',
    status varchar(32) not null,
    last_context_version integer not null default 0,
    created_at timestamp with time zone not null,
    updated_at timestamp with time zone not null,
    constraint fk_session_project foreign key (project_id) references project(id)
);

update assistant_session set default_user_id = 'default' where default_user_id = 'default_user';

create table if not exists assistant_message (
    id varchar(64) primary key,
    session_id varchar(64) not null,
    role varchar(32) not null,
    content text not null,
    model_name varchar(100),
    trace_id varchar(64) not null,
    created_at timestamp with time zone not null,
    constraint fk_message_session foreign key (session_id) references assistant_session(id)
);

create table if not exists assistant_context_snapshot (
    id varchar(64) primary key,
    session_id varchar(64) not null,
    project_id varchar(64) not null,
    page varchar(100) not null,
    selection_json text not null,
    allowed_resource_ids_json text not null,
    resource_versions_json text not null,
    context_hash varchar(128) not null,
    expires_at timestamp with time zone not null,
    created_at timestamp with time zone not null
);

create table if not exists assistant_plan (
    id varchar(64) primary key,
    session_id varchar(64) not null,
    context_snapshot_id varchar(64) not null,
    goal text not null,
    summary varchar(4000) not null,
    version integer not null,
    plan_hash varchar(128) not null,
    risk_level varchar(64) not null,
    status varchar(64) not null,
    affected_resources_json text not null,
    expires_at timestamp with time zone not null,
    confirmed_at timestamp with time zone,
    created_at timestamp with time zone not null
);

alter table assistant_plan add column if not exists execution_mode varchar(20) not null default 'APPROVAL';
alter table assistant_plan add column if not exists dynamic_agent boolean not null default false;
alter table assistant_plan add column if not exists tacit_task varchar(40);
alter table assistant_plan alter column goal type text;

create table if not exists assistant_plan_step (
    id varchar(64) primary key,
    plan_id varchar(64) not null,
    step_order integer not null,
    tool_name varchar(160) not null,
    tool_mode varchar(32) not null,
    title varchar(300) not null,
    description varchar(1000) not null,
    arguments_json text not null,
    risk_level varchar(64) not null,
    requires_confirmation boolean not null,
    status varchar(64) not null,
    constraint fk_step_plan foreign key (plan_id) references assistant_plan(id)
);

create table if not exists assistant_run (
    id varchar(64) primary key,
    session_id varchar(64) not null,
    plan_id varchar(64) not null,
    idempotency_key varchar(100) not null unique,
    trace_id varchar(64) not null,
    status varchar(64) not null,
    current_step integer not null default 0,
    result_summary text not null default '',
    created_at timestamp with time zone not null,
    started_at timestamp with time zone,
    finished_at timestamp with time zone
);

alter table assistant_plan_step add column if not exists error_detail text not null default '';
alter table assistant_run add column if not exists effects_json text not null default '{}';
alter table assistant_run add column if not exists gateway_token varchar(128) not null default '';
alter table assistant_run add column if not exists continuous_agent boolean not null default false;
alter table assistant_run add column if not exists approval_count integer not null default 0;

create table if not exists agent_work (
    run_id varchar(64) primary key references assistant_run(id) on delete cascade,
    stages_json text not null
);
alter table agent_work add column if not exists description varchar(240);
create table if not exists artifact_review (
    id varchar(64) primary key,
    project_id varchar(64) not null references project(id),
    resource_id varchar(64) not null,
    resource_version integer not null,
    reviewed_by varchar(100) not null,
    reviewed_at timestamp with time zone not null
);
create index if not exists idx_artifact_review_project on artifact_review(project_id, reviewed_by);

create table if not exists assistant_event (
    id varchar(64) primary key,
    session_id varchar(64) not null,
    run_id varchar(64),
    event_seq bigint not null,
    event_type varchar(100) not null,
    payload_json text not null,
    created_at timestamp with time zone not null,
    constraint uq_event_seq unique (session_id, event_seq)
);

create index if not exists idx_session_project on assistant_session(project_id);
create index if not exists idx_plan_session on assistant_plan(session_id);
create index if not exists idx_event_session_seq on assistant_event(session_id, event_seq);

create table if not exists data_connection (
    id varchar(64) primary key,
    project_id varchar(64) not null,
    name varchar(200) not null,
    source_type varchar(32) not null,
    jdbc_url varchar(2000) not null,
    username varchar(300) not null default '',
    secret_ref text not null default '',
    options_json text not null,
    status varchar(32) not null,
    last_test_message varchar(1000) not null default '',
    last_tested_at timestamp with time zone,
    created_at timestamp with time zone not null,
    updated_at timestamp with time zone not null,
    constraint fk_connection_project foreign key (project_id) references project(id)
);

alter table data_connection alter column secret_ref type text;

create table if not exists extract_job (
    id varchar(64) primary key,
    project_id varchar(64) not null,
    connection_id varchar(64) not null,
    name varchar(300) not null,
    sql_text text not null,
    sql_fingerprint varchar(128) not null,
    status varchar(32) not null,
    fetch_size integer not null,
    row_count bigint not null default 0,
    byte_count bigint not null default 0,
    output_path varchar(2000),
    output_name varchar(500),
    checksum varchar(128),
    error_message varchar(2000) not null default '',
    trace_id varchar(64) not null,
    heartbeat_at timestamp with time zone,
    created_at timestamp with time zone not null,
    started_at timestamp with time zone,
    finished_at timestamp with time zone,
    constraint fk_extract_project foreign key (project_id) references project(id),
    constraint fk_extract_connection foreign key (connection_id) references data_connection(id)
);

create index if not exists idx_connection_project on data_connection(project_id);
create index if not exists idx_extract_project_created on extract_job(project_id, created_at);
create index if not exists idx_extract_status_heartbeat on extract_job(status, heartbeat_at);

create table if not exists file_resource (
    id varchar(64) primary key,
    project_id varchar(64) not null,
    name varchar(500) not null,
    media_type varchar(300) not null,
    status varchar(32) not null,
    current_version integer not null,
    created_at timestamp with time zone not null,
    updated_at timestamp with time zone not null,
    constraint fk_file_project foreign key (project_id) references project(id)
);

create table if not exists file_version (
    id varchar(64) primary key,
    resource_id varchar(64) not null,
    version_number integer not null,
    original_name varchar(500) not null,
    media_type varchar(300) not null,
    storage_path varchar(2000) not null,
    size_bytes bigint not null,
    checksum varchar(128) not null,
    parse_status varchar(32) not null,
    parse_message varchar(2000) not null default '',
    created_at timestamp with time zone not null,
    parsed_at timestamp with time zone,
    constraint fk_version_resource foreign key (resource_id) references file_resource(id),
    constraint uq_resource_version unique (resource_id, version_number)
);

alter table file_version add column if not exists parse_lease_id varchar(36);
alter table file_version add column if not exists parse_lease_until timestamp with time zone;
create index if not exists idx_file_parse_queue on file_version(parse_status,parse_lease_until,created_at);
-- Complete the resource half of a pre-lease parse interrupted after publishing its version.
update file_resource set status=(select v.parse_status from file_version v
    where v.resource_id=file_resource.id and v.version_number=file_resource.current_version)
where status='PROCESSING' and exists(select 1 from file_version v
    where v.resource_id=file_resource.id and v.version_number=file_resource.current_version
      and v.parse_status in ('READY','FAILED'));

create table if not exists knowledge_ref (
    id varchar(128) primary key,
    project_id varchar(64) not null,
    resource_id varchar(64) not null,
    file_version_id varchar(64) not null,
    version_number integer not null,
    chunk_index integer not null,
    source_name varchar(500) not null,
    text_content text not null,
    location_json text not null,
    content_hash varchar(128) not null,
    created_at timestamp with time zone not null,
    constraint fk_ref_project foreign key (project_id) references project(id),
    constraint fk_ref_resource foreign key (resource_id) references file_resource(id),
    constraint fk_ref_version foreign key (file_version_id) references file_version(id),
    constraint uq_ref_version_chunk unique (file_version_id, chunk_index)
);

create index if not exists idx_file_project_updated on file_resource(project_id, updated_at);
create index if not exists idx_ref_project_resource on knowledge_ref(project_id, resource_id, version_number);

create table if not exists pasted_import_provenance (
    resource_id varchar(64) primary key,
    project_id varchar(64) not null,
    source_agent varchar(200) not null,
    source_question varchar(2000) not null,
    captured_at timestamp with time zone not null,
    detected_format varchar(32) not null,
    raw_hash varchar(128) not null,
    raw_content text not null,
    created_at timestamp with time zone not null,
    constraint fk_pasted_import_resource foreign key (resource_id) references file_resource(id),
    constraint fk_pasted_import_project foreign key (project_id) references project(id)
);

create index if not exists idx_pasted_import_project on pasted_import_provenance(project_id, created_at);

create table if not exists spreadsheet_conversion_job (
    resource_id varchar(64) primary key,
    version_number integer not null,
    status varchar(32) not null,
    rows_per_file integer not null,
    processed_rows bigint not null default 0,
    part_count integer not null default 0,
    error_message varchar(2000) not null default '',
    started_at timestamp with time zone,
    finished_at timestamp with time zone,
    updated_at timestamp with time zone not null,
    constraint fk_conversion_resource foreign key (resource_id) references file_resource(id)
);

create table if not exists spreadsheet_conversion_part (
    id varchar(64) primary key,
    resource_id varchar(64) not null,
    version_number integer not null,
    sequence_number integer not null,
    sheet_name varchar(500) not null,
    part_number integer not null,
    row_count bigint not null,
    name varchar(500) not null,
    storage_path varchar(2000) not null,
    size_bytes bigint not null,
    checksum varchar(128) not null,
    created_at timestamp with time zone not null,
    constraint fk_conversion_part_resource foreign key (resource_id) references file_resource(id),
    constraint uq_conversion_part_sequence unique (resource_id, version_number, sequence_number)
);

create index if not exists idx_conversion_part_resource on spreadsheet_conversion_part(resource_id, version_number);

create table if not exists deliverable_resource (
    id varchar(64) primary key,
    project_id varchar(64) not null,
    name varchar(300) not null,
    format varchar(32) not null,
    current_version integer not null,
    status varchar(32) not null,
    created_at timestamp with time zone not null,
    updated_at timestamp with time zone not null,
    constraint fk_deliverable_project foreign key (project_id) references project(id)
);

-- A canvas has one immutable source in the current private project. Deleting
-- the output removes the lookup too. No copies of prompts or original files.
create table if not exists assistant_canvas (
    resource_id varchar(64) primary key references deliverable_resource(id) on delete cascade,
    project_id varchar(64) not null,
    session_id varchar(64) not null,
    owner_id varchar(64) not null,
    origin_kind varchar(12) not null,
    origin_id varchar(64) not null,
    sources_json text not null,
    created_at timestamp with time zone not null,
    unique(project_id,session_id,origin_kind,origin_id)
);

-- A recipient may read a frozen excerpt only while both users still share the project.
-- No document ACLs, grant propagation or link back to the sender's private session.
create table if not exists assistant_canvas_review (
    id varchar(64) primary key,
    resource_id varchar(64) not null references assistant_canvas(resource_id) on delete cascade,
    document_version integer not null,
    start_pos integer not null,
    owner_id varchar(64) not null,
    recipient varchar(64) not null,
    tenant_id varchar(64),
    project_id varchar(64),
    run_id varchar(64),
    request_hash varchar(80) not null,
    question text not null,
    excerpt text not null,
    answer text,
    state varchar(16) not null check(state in ('AI','OPEN','ANSWERED','CLOSED','WITHDRAWN')),
    created_at timestamp with time zone not null default current_timestamp,
    check((run_id is null and tenant_id is not null and project_id is not null and state<>'AI')
        or (run_id is not null and tenant_id is null and project_id is null and state='AI'))
);
create index if not exists idx_canvas_review_from on assistant_canvas_review(owner_id,state);
create index if not exists idx_canvas_review_to on assistant_canvas_review(recipient,state);
create index if not exists idx_canvas_review_history on assistant_canvas_review(resource_id,created_at);

create table if not exists deliverable_version (
    id varchar(64) primary key,
    resource_id varchar(64) not null,
    version_number integer not null,
    storage_path varchar(2000) not null,
    size_bytes bigint not null,
    checksum varchar(128) not null,
    source_spec_json text not null,
    created_at timestamp with time zone not null,
    constraint fk_deliverable_version_resource foreign key (resource_id) references deliverable_resource(id),
    constraint uq_deliverable_version unique (resource_id, version_number)
);

create index if not exists idx_deliverable_project on deliverable_resource(project_id, updated_at);

create table if not exists workflow_definition (
    id varchar(64) primary key,
    project_id varchar(64) not null,
    name varchar(300) not null,
    description varchar(2000) not null default '',
    status varchar(32) not null,
    current_version integer not null,
    next_run_at timestamp with time zone,
    created_at timestamp with time zone not null,
    updated_at timestamp with time zone not null,
    constraint fk_workflow_project foreign key (project_id) references project(id)
);

alter table workflow_definition add column if not exists next_run_at timestamp with time zone;

create table if not exists workflow_version (
    id varchar(64) primary key,
    workflow_id varchar(64) not null,
    version_number integer not null,
    definition_json text not null,
    created_at timestamp with time zone not null,
    constraint fk_workflow_version_definition foreign key (workflow_id) references workflow_definition(id),
    constraint uq_workflow_version unique (workflow_id, version_number)
);

create table if not exists workflow_run (
    id varchar(64) primary key,
    workflow_id varchar(64) not null,
    project_id varchar(64) not null,
    workflow_version integer not null,
    retry_of_run_id varchar(64),
    trigger_type varchar(32) not null default 'MANUAL',
    status varchar(32) not null,
    current_node_id varchar(100),
    output_json text not null default '{}',
    error_message varchar(2000) not null default '',
    trace_id varchar(64) not null,
    created_at timestamp with time zone not null,
    started_at timestamp with time zone,
    finished_at timestamp with time zone,
    constraint fk_workflow_run_definition foreign key (workflow_id) references workflow_definition(id),
    constraint fk_workflow_run_project foreign key (project_id) references project(id)
);

alter table workflow_run add column if not exists trigger_type varchar(32) not null default 'MANUAL';

create table if not exists workflow_node_run (
    id varchar(64) primary key,
    run_id varchar(64) not null,
    node_id varchar(100) not null,
    node_name varchar(300) not null,
    node_type varchar(64) not null,
    step_order integer not null,
    status varchar(32) not null,
    input_json text not null default '{}',
    output_json text not null default '{}',
    error_message varchar(2000) not null default '',
    started_at timestamp with time zone,
    finished_at timestamp with time zone,
    constraint fk_workflow_node_run foreign key (run_id) references workflow_run(id),
    constraint uq_workflow_run_node unique (run_id, node_id)
);

create index if not exists idx_workflow_project_updated on workflow_definition(project_id, updated_at);
create index if not exists idx_workflow_next_run on workflow_definition(next_run_at);
create index if not exists idx_workflow_run_definition on workflow_run(workflow_id, created_at);
create index if not exists idx_workflow_node_run_run on workflow_node_run(run_id, step_order);

create table if not exists analysis_skill (
    id varchar(64) primary key,
    project_id varchar(64) not null,
    name varchar(200) not null,
    description varchar(1000) not null default '',
    instructions text not null,
    source_name varchar(500) not null,
    content_hash varchar(128) not null,
    created_at timestamp with time zone not null,
    updated_at timestamp with time zone not null,
    constraint fk_analysis_skill_project foreign key (project_id) references project(id),
    constraint uq_analysis_skill_name unique (project_id, name)
);

create index if not exists idx_analysis_skill_project on analysis_skill(project_id, updated_at);

create table if not exists workflow_activity_run (
    id varchar(64) primary key,
    run_id varchar(64) not null,
    node_run_id varchar(64) not null,
    activity_order integer not null,
    activity_type varchar(32) not null,
    capability varchar(200) not null default '',
    title varchar(300) not null,
    status varchar(32) not null,
    input_json text not null default '{}',
    output_json text not null default '{}',
    error_message varchar(2000) not null default '',
    started_at timestamp with time zone,
    finished_at timestamp with time zone,
    constraint fk_activity_run foreign key (run_id) references workflow_run(id),
    constraint fk_activity_node_run foreign key (node_run_id) references workflow_node_run(id),
    constraint uq_activity_order unique (node_run_id, activity_order)
);

create table if not exists workflow_lineage_edge (
    id varchar(64) primary key,
    run_id varchar(64) not null,
    node_run_id varchar(64),
    source_kind varchar(40) not null,
    source_ref varchar(200) not null,
    source_version integer,
    target_kind varchar(40) not null,
    target_ref varchar(200) not null,
    target_version integer,
    relation varchar(64) not null,
    details_json text not null default '{}',
    created_at timestamp with time zone not null,
    constraint fk_lineage_run foreign key (run_id) references workflow_run(id),
    constraint fk_lineage_node_run foreign key (node_run_id) references workflow_node_run(id)
);

create table if not exists workflow_run_event (
    id varchar(64) primary key,
    run_id varchar(64) not null,
    event_seq bigint not null,
    event_type varchar(100) not null,
    node_id varchar(100) not null default '',
    node_name varchar(300) not null default '',
    status varchar(32) not null default '',
    progress integer not null default 0,
    message varchar(2000) not null default '',
    content text not null default '',
    created_at timestamp with time zone not null,
    constraint fk_workflow_event_run foreign key (run_id) references workflow_run(id),
    constraint uq_workflow_event_seq unique (run_id, event_seq)
);

create table if not exists workflow_template (
    id varchar(64) primary key,
    name varchar(300) not null,
    description varchar(2000) not null default '',
    category varchar(100) not null default '通用',
    definition_json text not null,
    built_in boolean not null default false,
    created_at timestamp with time zone not null,
    updated_at timestamp with time zone not null
);

create table if not exists agent_memory (
    id varchar(64) primary key,
    actor_id varchar(64) not null default 'default_user',
    project_id varchar(64),
    memory_scope varchar(32) not null,
    memory_key varchar(200) not null,
    value_json text not null,
    source_ref varchar(300) not null default '',
    status varchar(32) not null default 'ACTIVE',
    created_at timestamp with time zone not null,
    updated_at timestamp with time zone not null,
    constraint uq_agent_memory unique (actor_id, project_id, memory_scope, memory_key)
);

create index if not exists idx_activity_run_node on workflow_activity_run(run_id, node_run_id, activity_order);
create index if not exists idx_lineage_run on workflow_lineage_edge(run_id, node_run_id);
create index if not exists idx_lineage_target on workflow_lineage_edge(target_kind, target_ref);
create index if not exists idx_workflow_event_run on workflow_run_event(run_id, event_seq);
create index if not exists idx_agent_memory_scope on agent_memory(actor_id, project_id, memory_scope);

create table if not exists office_working_copy (
    source_kind varchar(32) not null,
    source_id varchar(64) not null,
    resource_id varchar(64) not null,
    created_at timestamp with time zone not null,
    primary key (source_kind, source_id),
    constraint fk_office_copy_resource foreign key (resource_id) references file_resource(id)
);

create table if not exists workspace_folder (
    id varchar(64) primary key,
    project_id varchar(64) not null,
    parent_id varchar(64),
    root_kind varchar(32) not null,
    name varchar(200) not null,
    sort_order integer not null default 0,
    created_at timestamp with time zone not null,
    updated_at timestamp with time zone not null,
    constraint fk_workspace_folder_project foreign key (project_id) references project(id),
    constraint fk_workspace_folder_parent foreign key (parent_id) references workspace_folder(id),
    constraint uq_workspace_folder_name unique (project_id, parent_id, root_kind, name)
);

create table if not exists workspace_resource_location (
    project_id varchar(64) not null,
    resource_type varchar(64) not null,
    resource_id varchar(64) not null,
    folder_id varchar(64) not null,
    updated_at timestamp with time zone not null,
    primary key (project_id, resource_type, resource_id),
    constraint fk_workspace_location_project foreign key (project_id) references project(id),
    constraint fk_workspace_location_folder foreign key (folder_id) references workspace_folder(id)
);

create index if not exists idx_workspace_folder_project on workspace_folder(project_id, root_kind, parent_id, sort_order);
create index if not exists idx_workspace_location_folder on workspace_resource_location(folder_id);

create table if not exists assistant_model_settings (
    session_id varchar(64) primary key references assistant_session(id) on delete cascade,
    mode varchar(16) not null,
    base_url varchar(2000) not null,
    model varchar(200) not null,
    encrypted_key text not null
);

create table if not exists fixed_work_definition (
    id varchar(64) primary key,
    project_id varchar(64) not null references project(id),
    session_id varchar(64) not null references assistant_session(id),
    source_run_id varchar(64) not null references assistant_run(id),
    version integer not null,
    definition_json text not null,
    content_hash varchar(100) not null,
    verified boolean not null default false,
    created_at timestamp with time zone not null,
    unique(session_id, version)
);
create table if not exists fixed_work_run (
    id varchar(64) primary key,
    definition_id varchar(64) not null references fixed_work_definition(id),
    session_id varchar(64) not null references assistant_session(id),
    request_id varchar(64) not null,
    status varchar(32) not null,
    snapshot_json text not null,
    stages_json text not null,
    error text not null default '',
    created_at timestamp with time zone not null,
    finished_at timestamp with time zone,
    unique(session_id, request_id)
);

create table if not exists agent_work_title (
    project_id varchar(64) not null references project(id) on delete cascade,
    session_id varchar(64) not null references assistant_session(id) on delete cascade,
    title varchar(160) not null,
    primary key (project_id, session_id)
);

create table if not exists browser_agent_task (
    task_id varchar(128) primary key,
    step_id varchar(128) not null unique,
    owner_id varchar(128) not null,
    session_id varchar(128) not null,
    last_result text not null,
    created_at timestamp default current_timestamp not null
);

create table if not exists browser_procedure_artifact (
    task_id varchar(128) primary key references browser_agent_task(task_id),
    script_resource_id varchar(64) not null,
    parameters_resource_id varchar(64) not null,
    result_resource_id varchar(64) not null,
    content_hash varchar(64) not null
);

create table if not exists browser_task_artifact (
    task_id varchar(128) not null references browser_agent_task(task_id),
    part_key varchar(64) not null,
    resource_id varchar(64) not null,
    resource_version integer not null,
    primary key(task_id, part_key)
);

create table if not exists technical_artifact (
    owner_kind varchar(32) not null,
    owner_id varchar(128) not null,
    part_key varchar(100) not null,
    project_id varchar(64) not null,
    resource_id varchar(64) not null,
    resource_version integer not null,
    content_hash varchar(80) not null,
    created_at timestamp with time zone not null,
    primary key(owner_kind, owner_id, part_key)
);

create table if not exists technical_step_execution (
    run_id varchar(64) not null,
    step_id varchar(80) not null,
    definition_id varchar(64) not null,
    business_stage_id varchar(80) not null,
    step_order integer not null,
    code_hash varchar(80) not null,
    inputs_json text not null,
    output_json text not null default '{}',
    status varchar(32) not null,
    error text not null default '',
    started_at timestamp with time zone not null,
    finished_at timestamp with time zone,
    primary key(run_id, step_id)
);

alter table technical_step_execution add column if not exists replay_safe boolean not null default false;
alter table technical_step_execution add column if not exists progress_json text not null default '{}';

alter table browser_agent_task add column if not exists attachment_refs_json text not null default '[]';
alter table browser_agent_task add column if not exists bound_stage_ids text not null default '[]';
alter table browser_agent_task add column if not exists base_definition_id varchar(64) not null default '';
alter table browser_agent_task add column if not exists reconciled boolean not null default false;
alter table browser_agent_task add column if not exists reconciliation_error text not null default '';
alter table browser_agent_task add column if not exists reconciliation_checked_at timestamp with time zone;

create table if not exists browser_user_grant (
    id varchar(64) primary key,
    owner_id varchar(160) not null,
    kind varchar(32) not null,
    scope_key varchar(100) not null,
    label varchar(1000) not null,
    status varchar(32) not null,
    created_at timestamp with time zone not null,
    expires_at timestamp with time zone not null
);
create index if not exists idx_browser_grant_owner on browser_user_grant(owner_id, scope_key, status);
create table if not exists browser_approval_receipt (
    step_id varchar(64) primary key,
    owner_id varchar(160) not null,
    scope_key varchar(100) not null,
    consumed boolean not null default false
);
create table if not exists browser_authorization_audit (
    id varchar(64) primary key,
    owner_id varchar(160) not null,
    grant_id varchar(64) not null,
    step_id varchar(64) not null,
    event varchar(40) not null,
    label varchar(1000) not null,
    created_at timestamp with time zone not null
);
create index if not exists idx_browser_audit_owner on browser_authorization_audit(owner_id, created_at);
create table if not exists browser_authorized_session (
    session_id varchar(128) primary key,
    owner_id varchar(160) not null,
    grant_id varchar(64) not null,
    created_at timestamp with time zone not null
);

create table if not exists tacit_workspace (
    project_id varchar(64) primary key references project(id),
    revision bigint not null,
    selected_json text not null,
    source_stamp varchar(64) not null,
    state_json text not null
);

create table if not exists tacit_command_receipt (
    project_id varchar(64) not null references tacit_workspace(project_id),
    request_id varchar(128) not null,
    request_hash varchar(64) not null,
    committed_revision bigint not null,
    result_json text not null,
    actor_id varchar(64) not null,
    action varchar(40) not null,
    created_at timestamp with time zone not null,
    primary key (project_id, request_id)
);

create table if not exists tacit_review_event (
    project_id varchar(64) not null references tacit_workspace(project_id),
    revision bigint not null,
    action varchar(40) not null,
    target_id text not null,
    target_digest varchar(64) not null,
    target_json text not null,
    sources_json text not null,
    decision varchar(20) not null,
    actor_id varchar(64) not null,
    comment_text text not null,
    created_at timestamp with time zone not null,
    primary key (project_id, revision)
);

create table if not exists tacit_ontology_publication (
    id varchar(36) primary key,
    project_id varchar(64) not null references project(id),
    request_id varchar(128) not null,
    source_revision bigint not null,
    model_digest varchar(64) not null,
    target_id varchar(256) not null,
    actor_id varchar(64) not null,
    snapshot_json text not null,
    status varchar(20) not null,
    attempt integer not null,
    result_json text not null,
    created_at timestamp with time zone not null,
    updated_at timestamp with time zone not null,
    unique(project_id, request_id),
    unique(project_id, target_id, model_digest)
);
create index if not exists idx_tacit_publication_history on tacit_ontology_publication(project_id,created_at,id);
create table if not exists fixed_work_interaction (
    run_id varchar(128) primary key,
    interaction_json text not null
);

-- Workflow sharing is an ACL on native fixed definitions, not a second execution engine.
create table if not exists work_share (
 id varchar(64) primary key, project_id varchar(64) not null references project(id),
 session_id varchar(64) not null references assistant_session(id), definition_id varchar(64) not null references fixed_work_definition(id),
 owner_id varchar(64) not null, input_resource_id varchar(64) not null, created_at timestamp with time zone not null,
 unique(session_id)
);
create table if not exists work_share_grant (
 share_id varchar(64) not null references work_share(id), username varchar(64) not null,
 permission varchar(16) not null, primary key(share_id,username)
);
create table if not exists work_share_audit (
 id varchar(64) primary key, share_id varchar(64) not null, actor_id varchar(64) not null,
 action varchar(32) not null, target text not null, created_at timestamp with time zone not null
);
alter table fixed_work_definition alter column source_run_id drop not null;
alter table fixed_work_run add column if not exists actor_id varchar(64) not null default '';
alter table fixed_work_run add column if not exists input_text text not null default '';
alter table fixed_work_run add column if not exists share_id varchar(64) not null default '';

-- Personal conversations around shared work; never reuse the owner's Agent session.
create table if not exists work_conversation_turn (
 id varchar(64) primary key, share_id varchar(64) not null references work_share(id),
 actor_id varchar(64) not null, request_id varchar(64) not null,
 input_text text not null, reply text not null, intent varchar(32) not null,
 status varchar(24) not null, run_id varchar(128) not null,
 created_at timestamp with time zone not null,
 unique(share_id,actor_id,request_id)
);
create index if not exists idx_work_conversation_actor on work_conversation_turn(share_id,actor_id,created_at);

-- Business state is independent of files and technical step IDs.
create table if not exists business_object (
 id varchar(64) primary key, project_id varchar(64) not null references project(id),
 object_key varchar(100) not null, title varchar(200) not null, schema_json text not null,
 current_version integer not null default 0, updated_at timestamp with time zone not null,
 unique(project_id, object_key)
);
create table if not exists business_object_version (
 object_id varchar(64) not null references business_object(id), version integer not null,
 rows_json text not null, evidence_json text not null, operation_key varchar(200) not null,
 request_hash varchar(64) not null, actor_id varchar(100) not null, run_id varchar(64) not null,
 created_at timestamp with time zone not null, primary key(object_id,version), unique(object_id,operation_key)
);
create table if not exists business_source_collection (
 id varchar(64) primary key, project_id varchar(64) not null references project(id),
 collection_key varchar(100) not null, title varchar(200) not null, created_at timestamp with time zone not null,
 unique(project_id,collection_key)
);
create table if not exists business_source_revision (
 id varchar(64) primary key, collection_id varchar(64) not null references business_source_collection(id),
 item_key varchar(200) not null, revision varchar(100) not null, title varchar(200) not null,
 content text not null, content_hash varchar(64) not null, source_url varchar(2000) not null,
 happened_at timestamp with time zone not null, received_at timestamp with time zone not null,
 unique(collection_id,item_key,revision)
);
create table if not exists business_source_consumption (
 object_id varchar(64) not null references business_object(id), consumer_key varchar(100) not null,
 revision_id varchar(64) not null references business_source_revision(id), object_version integer not null,
 primary key(object_id,consumer_key,revision_id)
);
create table if not exists business_automation (
 id varchar(64) primary key, project_id varchar(64) not null references project(id),
 session_id varchar(64) not null, definition_id varchar(64) not null, owner_id varchar(100) not null,
 title varchar(200) not null, interval_minutes integer not null, enabled boolean not null,
 next_at timestamp with time zone not null, pending_request varchar(64) not null default '',
 last_run varchar(64) not null default '', last_error varchar(1000) not null default '',
 updated_at timestamp with time zone not null, unique(project_id,session_id)
);
create table if not exists business_connection (
 id varchar(64) primary key, project_id varchar(64) not null references project(id), connection_key varchar(100) not null,
 title varchar(200) not null, base_url varchar(2000) not null, token_cipher text not null,
 write_fields_json text not null, enabled boolean not null default true, created_at timestamp with time zone not null,
 unique(project_id,connection_key)
);
create table if not exists business_external_operation (
 id varchar(64) primary key, connection_id varchar(64) not null references business_connection(id),
 operation_key varchar(200) not null, record_id varchar(200) not null, request_hash varchar(64) not null,
 status varchar(40) not null, request_json text not null, result_json text not null default '{}',
 error varchar(1000) not null default '', created_at timestamp with time zone not null, updated_at timestamp with time zone not null,
 unique(connection_id,operation_key)
);
create table if not exists business_source_cursor (
 project_id varchar(64) not null references project(id), collection_key varchar(100) not null,
 connection_key varchar(100) not null, cursor_value varchar(2000) not null,
 updated_at timestamp with time zone not null, primary key(project_id,collection_key,connection_key)
);

-- User-facing library classification; never changes or deletes underlying resources.
create table if not exists business_catalog (
  project_id varchar(36) primary key references project(id),
  version integer not null,
  rules_json text not null
);

-- Preserve the previous catalog's labels as project data, never as defaults for new projects.
alter table business_catalog add column if not exists categories_json text;
update business_catalog set categories_json='[{"id":"LEDGER","title":"业务台账"},{"id":"ANALYSIS","title":"分析看板"},{"id":"REPORT","title":"汇报成果"},{"id":"SOURCE","title":"原始资料"}]' where categories_json is null;

-- Durable fixed-work queue and recovery lineage. Existing run history stays intact.
alter table fixed_work_run add column if not exists parent_run_id varchar(64) not null default '';
alter table fixed_work_run add column if not exists quality_json text not null default '{"status":"NOT_CONFIGURED","checks":[]}';
create index if not exists fixed_work_queue on fixed_work_run(status, created_at, id);

create table if not exists execution_review (
 id varchar(64) primary key, run_id varchar(64) not null references fixed_work_run(id) on delete cascade,
 definition_id varchar(64) not null, project_id varchar(64) not null, actor_id varchar(64) not null,
 request_id varchar(64) not null, kind varchar(32) not null, outcome varchar(32) not null,
 note varchar(2000) not null, created_at timestamp with time zone not null,
 unique(run_id, request_id)
);
create index if not exists idx_execution_review_run on execution_review(run_id, created_at);

create table if not exists user_account (
 username varchar(64) primary key, password_hash varchar(300) not null,
 role varchar(16) not null, enabled boolean not null default true,
 session_version integer not null default 0, created_at timestamp with time zone not null
);

create table if not exists assistant_crew (
    id varchar(64) primary key,
    owner_id varchar(64) not null references user_account(username),
    name varchar(48) not null,
    name_key varchar(144) not null,
    roles_json text not null,
    version integer not null check (version > 0),
    updated_at timestamp with time zone not null,
    unique (owner_id, name_key)
);

create table if not exists account_invitation (
 token_hash varchar(64) primary key, username varchar(64) not null, kind varchar(16) not null,
 expires_at timestamp with time zone not null, used boolean not null default false, created_by varchar(64) not null
);
create index if not exists idx_account_invitation_user on account_invitation(username);

alter table user_account add column if not exists usage_day varchar(10) not null default '';
alter table user_account add column if not exists usage_count integer not null default 0;

-- Execution clock is separate from queue admission time.
alter table fixed_work_run add column if not exists started_at timestamp with time zone;
alter table execution_review add column if not exists support_status varchar(24) not null default 'OPEN';
alter table execution_review add column if not exists resolution text not null default '';
alter table execution_review add column if not exists revision integer not null default 0;
alter table execution_review add column if not exists handled_by varchar(128) not null default '';
alter table execution_review add column if not exists handled_at timestamp with time zone;

create table if not exists assistant_request_receipt (
 session_id varchar(64) not null references assistant_session(id) on delete cascade,
 request_id varchar(64) not null, request_hash varchar(100) not null,
 response_json text not null, created_at timestamp with time zone not null,
 primary key(session_id, request_id)
);

-- Persist schedule semantics and every logical trigger, independently of fixed execution runs.
alter table business_automation add column if not exists schedule_type varchar(24) not null default 'INTERVAL';
alter table business_automation add column if not exists cron_expression varchar(120) not null default '';
alter table business_automation add column if not exists timezone varchar(80) not null default 'Asia/Shanghai';
alter table business_automation add column if not exists first_at timestamp with time zone;
alter table business_automation add column if not exists active_fire varchar(64) not null default '';
create table if not exists business_automation_fire (
 id varchar(64) primary key, automation_id varchar(64) not null references business_automation(id),
 scheduled_at timestamp with time zone not null, status varchar(40) not null,
 first_run_id varchar(64) not null default '', run_id varchar(64) not null default '',
 retry_count integer not null default 0, error text not null default '', updated_at timestamp with time zone not null,
 unique(automation_id,scheduled_at)
);


-- Durable, unpublished generation plans and exact phase receipts. Separate
-- from published fixed definitions and from the lifetime of an Agent process.
create table if not exists document_generation_job (
    id varchar(64) primary key,
    project_id varchar(64) not null,
    session_id varchar(64) not null,
    actor_id varchar(100) not null,
    stage_id varchar(80) not null,
    original_run_id varchar(64) not null,
    last_run_id varchar(64) not null,
    arguments_json text not null,
    plan_json text not null,
    snapshot_json text not null,
    stages_json text not null,
    status varchar(32) not null,
    last_error text not null default '',
    created_at timestamp with time zone not null,
    updated_at timestamp with time zone not null
);
create unique index if not exists document_generation_run_stage on document_generation_job(last_run_id, stage_id);
create index if not exists document_generation_resume on document_generation_job(session_id,actor_id,last_run_id,status);

-- Version-bound artifact quality lifecycle, shared by initial generation and
-- fixed execution. A failed review/revision resumes from these receipts.
create table if not exists artifact_quality_checkpoint (
    id varchar(160) primary key,
    project_id varchar(64) not null,
    session_id varchar(64) not null,
    actor_id varchar(100) not null,
    contract_hash varchar(100) not null,
    original_json text not null,
    candidates_json text not null,
    findings_json text not null,
    revised_json text not null,
    round_number integer not null,
    status varchar(32) not null,
    receipt_json text not null default '',
    updated_at timestamp with time zone not null
);
create table if not exists artifact_quality_event (
    id varchar(64) primary key,
    checkpoint_id varchar(160) not null references artifact_quality_checkpoint(id) on delete cascade,
    round_number integer not null,
    event_type varchar(40) not null,
    details_json text not null,
    created_at timestamp with time zone not null
);
create index if not exists artifact_quality_event_lookup on artifact_quality_event(checkpoint_id,created_at);

-- The business workflow is retained independently of executable publication.
-- Each changed snapshot is immutable and identifies the original execution receipts.
create table if not exists workflow_capture (
    project_id varchar(64) not null references project(id) on delete cascade,
    session_id varchar(64) not null references assistant_session(id) on delete cascade,
    revision integer not null,
    content_hash varchar(100) not null,
    capture_json text not null,
    updated_at timestamp with time zone not null,
    primary key(project_id, session_id)
);
create table if not exists workflow_capture_revision (
    project_id varchar(64) not null,
    session_id varchar(64) not null,
    revision integer not null,
    content_hash varchar(100) not null,
    capture_json text not null,
    created_at timestamp with time zone not null,
    primary key(project_id, session_id, revision),
    foreign key(project_id, session_id) references workflow_capture(project_id, session_id) on delete cascade
);

-- Immutable first-execution component contract and per-run dispatch receipts.
create table if not exists technical_workflow_plan (
    run_id varchar(64) primary key references assistant_run(id) on delete cascade,
    plan_hash varchar(128) not null,
    plan_json text not null,
    created_at timestamp with time zone not null
);
create table if not exists technical_component_execution (
    run_id varchar(64) not null references technical_workflow_plan(run_id) on delete cascade,
    component_id varchar(80) not null,
    component_order integer not null,
    status varchar(32) not null,
    step_id varchar(64) not null default '',
    bound_args_json text not null default '{}',
    output_json text not null default '{}',
    error_detail text not null default '',
    updated_at timestamp with time zone not null,
    primary key(run_id,component_id)
);

create table if not exists manual_browser_component (
    id varchar(64) primary key,
    project_id varchar(64) not null,
    session_id varchar(64) not null,
    stage_id varchar(160) not null,
    owner_id varchar(64) not null,
    title varchar(120) not null,
    program_hash varchar(64) not null,
    recorder_id varchar(36) not null,
    status varchar(24) not null,
    step_count integer not null,
    created_at timestamp with time zone not null,
    updated_at timestamp with time zone not null,
    unique(project_id,session_id,stage_id,program_hash)
);

-- The first accepted demonstration pins the component for this workflow slot.
create table if not exists guided_browser_binding (
    slot_id varchar(36) primary key,
    project_id varchar(36) not null,
    session_id varchar(36) not null,
    stage_id varchar(160) not null,
    owner_id varchar(160) not null,
    component_id varchar(36) not null,
    accepted_run_id varchar(36) not null
);

create table if not exists guided_browser_download (
    task_id varchar(36) not null,
    download_id varchar(36) not null,
    resource_id varchar(36) not null,
    primary key(task_id,download_id)
);

-- Each provider call owns one receipt. Unknown token counts stay NULL.
create table if not exists model_call_observation (
    id varchar(64) primary key,
    session_id varchar(64) not null references assistant_session(id) on delete cascade,
    run_id varchar(64) not null,
    stage varchar(320) not null,
    model varchar(200) not null,
    retry boolean not null,
    started_at timestamp with time zone not null,
    finished_at timestamp with time zone,
    input_tokens bigint,
    output_tokens bigint,
    cached_tokens bigint
);
create index if not exists model_call_by_run on model_call_observation(session_id,run_id);
create index if not exists model_call_by_start on model_call_observation(started_at);
create table if not exists guided_attempt_observation (
    task_id varchar(64) primary key,
    run_id varchar(64) not null references fixed_work_run(id) on delete cascade,
    stage varchar(160) not null,
    mode varchar(12) not null,
    outcome varchar(16) not null,
    started_at timestamp with time zone not null,
    finished_at timestamp with time zone
);
create index if not exists guided_attempt_by_start on guided_attempt_observation(started_at);

-- A guided step suspends its run without holding an executor thread.
create table if not exists guided_checkpoint (
    task_id varchar(64) primary key references guided_attempt_observation(task_id) on delete cascade,
    run_id varchar(64) not null references fixed_work_run(id) on delete cascade,
    step_id varchar(80) not null,
    owner_id varchar(160) not null,
    state varchar(16) not null,
    pending_json text not null,
    result_json text,
    unique(run_id,step_id)
);
create index if not exists guided_checkpoint_state on guided_checkpoint(state,run_id);
alter table technical_workflow_plan add column if not exists base_version integer;

create table if not exists business_projection_file (
    object_id varchar(64) not null,
    view_key varchar(120) not null,
    object_version integer not null,
    file_id varchar(64) not null,
    file_version integer not null,
    primary key (object_id, view_key)
);

-- Private text-only runs never join shared work history or team task tables.
create table if not exists assistant_crew_run (
    id varchar(64) primary key,
    session_id varchar(64) not null references assistant_session(id) on delete cascade,
    owner_id varchar(64) not null references user_account(username),
    request_id varchar(64) not null,
    request_hash varchar(80) not null,
    name varchar(200) not null,
    title varchar(160) not null,
    members_json text not null,
    crew_json text not null,
    input_text text not null,
    outputs_json text not null,
    completed integer not null,
    total integer not null,
    status varchar(16) not null,
    error varchar(300) not null default '',
    created_at timestamp with time zone not null,
    unique (session_id, owner_id, request_id)
);
create index if not exists idx_crew_run_history on assistant_crew_run(session_id, owner_id, created_at);

-- Keep minimal provenance across a private history/file deletion. A renamed byte-for-byte
-- duplicate must not bypass review. No task text, employee evidence or file body lives here.
create table if not exists assistant_crew_delivery (
    resource_id varchar(64) not null,
    version_number integer not null,
    owner_id varchar(64) not null,
    checksum varchar(128) not null,
    run_id varchar(64),
    bound_task boolean not null,
    -- On H2 2.4 a constant IN list in a CHECK can retain the initializer's closed
    -- session. CASE keeps validation working across pooled connections and restarts.
    state varchar(12) not null check(case state
        when 'LEGACY' then true when 'CHECK' then true when 'BLOCKED' then true
        when 'CLEAR' then true when 'VERIFIED' then true else false end),
    primary key(resource_id,version_number)
);
create index if not exists idx_crew_delivery_owner on assistant_crew_delivery(owner_id,checksum);
-- Existing original AI files have no reliable evidence of review, even after an old
-- session was deleted. Manual edits with distinct bytes are separate versions.
insert into assistant_crew_delivery(resource_id,version_number,owner_id,checksum,bound_task,state)
select v.resource_id,v.version_number,p.owner_id,v.checksum,true,'LEGACY'
from deliverable_version v join deliverable_resource r on r.id=v.resource_id join project p on p.id=r.project_id
where v.version_number=1 and p.owner_id is not null
  and not exists (select 1 from assistant_crew_delivery d where d.resource_id=v.resource_id and d.version_number=1)
  and v.source_spec_json like '%"crewRun"%'
on conflict do nothing;

-- Explicitly authorized tool jobs extend existing private member runs. Null keeps plain text runs tool-free.
alter table assistant_crew_run add column if not exists work_json text;
-- Private routing metadata. Polling the owner's inbox must not read work_json, prompts or outputs.
alter table assistant_crew_run add column if not exists target_version bigint;
alter table assistant_crew_run add column if not exists handoff varchar(20);
alter table assistant_crew_run add column if not exists attention_dismissed boolean default false not null;
-- One executor owns each attempt. Retries are separate, explicitly requested attempts.
alter table assistant_crew_run add column if not exists lease_owner varchar(36);
alter table assistant_crew_run add column if not exists lease_until timestamp with time zone;
alter table assistant_crew_run add column if not exists continued_as varchar(64);
create index if not exists idx_crew_run_expiry on assistant_crew_run(status,lease_until);
-- NULL = legacy or non-daily run. Never notify for an old or unrelated job on upgrade.
alter table assistant_crew_run add column if not exists daily_formats varchar(24);
alter table assistant_crew_run add column if not exists daily_seen boolean;
alter table assistant_crew_run add column if not exists daily_due timestamp with time zone;
create index if not exists idx_daily_due on assistant_crew_run(status,daily_due,created_at);
create index if not exists idx_daily_attention on assistant_crew_run(owner_id,daily_seen,created_at);
create table if not exists assistant_crew_capacity (id integer primary key);
create table if not exists assistant_crew_task_session (
    owner_id varchar(64) not null references user_account(username),
    tenant_id varchar(64) not null,
    task_id varchar(64) not null,
    session_id varchar(64) not null unique references assistant_session(id) on delete cascade,
    primary key (owner_id, tenant_id, task_id)
);

-- A personal WeTask delegation never creates a team task or grants access to a team project.
-- Pin both the employee mapping and private project. Archived sessions retain their isolation.
create table if not exists assistant_crew_wetask_session (
    session_id varchar(64) primary key references assistant_session(id) on delete cascade,
    project_id varchar(64) not null references project(id),
    owner_id varchar(64) not null references user_account(username),
    tenant_id varchar(64) not null,
    employee_hash varchar(64) not null,
    project_key varchar(256) not null,
    external_id varchar(160) not null
);
create index if not exists idx_crew_wetask_owner
    on assistant_crew_wetask_session(owner_id, tenant_id, project_key, external_id);

-- A document key stays stable across force saves. Final close advances generation.
create table if not exists office_live (
    id varchar(36) primary key, kind varchar(16) not null, resource_id varchar(64) not null,
    live_resource varchar(96) unique, title varchar(520) not null,
    owner_id varchar(64) not null, tenant_id varchar(64) not null, project_id varchar(64) not null,
    version integer not null, base_version integer not null, generation integer not null,
    last_save bigint not null default 0, state varchar(16) not null, drop_pending boolean not null default false,
    created_at timestamp with time zone not null default current_timestamp,
    updated_at timestamp with time zone not null default current_timestamp,
    expires_at timestamp with time zone not null
);
alter table office_live add column if not exists save_requested_at timestamp with time zone;
create index if not exists idx_office_live_active on office_live(state, expires_at);
create table if not exists office_live_member (
    room_id varchar(36) not null references office_live(id) on delete cascade,
    username varchar(64) not null,
    primary key(room_id,username)
);
create index if not exists idx_office_live_inbox on office_live_member(username,room_id);
create table if not exists office_live_receipt (
    room_id varchar(36) not null references office_live(id) on delete cascade,
    generation integer not null, receipt varchar(64) not null,
    version integer not null, saved_at timestamp with time zone not null default current_timestamp,
    primary key(room_id,generation,receipt)
);
