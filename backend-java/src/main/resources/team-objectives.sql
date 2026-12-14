-- Definition and immutable baseline. Point to one append-only revision for all mutable fields.
create table if not exists team_objective (
    tenant_id varchar(64) not null, project_id varchar(64) not null, id varchar(64) not null,
    source varchar(20) not null check (source in ('MANUAL','ACCEPTED_TASKS')),
    unit varchar(20) not null, baseline numeric(13,4) not null,
    created_at timestamp with time zone not null, version integer not null check (version > 0),
    primary key(tenant_id,id),
    foreign key(tenant_id,project_id) references team_project(tenant_id,id)
);
create index if not exists team_objective_project on team_objective(tenant_id,project_id);
create table if not exists team_objective_revision (
    tenant_id varchar(64) not null, objective_id varchar(64) not null, version integer not null,
    actor varchar(64) not null, action varchar(12) not null check (action in ('CREATE','EDIT','REPORT','ARCHIVE','RESTORE')),
    recorded_at timestamp with time zone not null,
    name varchar(100) not null, target numeric(13,4) not null, due_at timestamp with time zone not null,
    reporter varchar(64), actual numeric(13,4) not null, observed_at timestamp with time zone not null,
    evidence varchar(1000) not null, has_report boolean not null,
    primary key(tenant_id,objective_id,version),
    foreign key(tenant_id,objective_id) references team_objective(tenant_id,id),
    foreign key(tenant_id,actor) references team_member(tenant_id,username),
    foreign key(tenant_id,reporter) references team_member(tenant_id,username)
);

-- Goal -> commitments. Current status, assignee and evidence always come from the original tasks.
create table if not exists team_execution (
    tenant_id varchar(64) not null, id varchar(64) not null, unit_id varchar(64) not null,
    project_id varchar(64) not null, objective_id varchar(64), objective_version integer,
    goal varchar(500) not null, deadline timestamp with time zone not null, method_id varchar(64),
    actor varchar(64) not null, created_at timestamp with time zone not null,
    primary key(tenant_id,id),
    foreign key(tenant_id,actor) references team_member(tenant_id,username),
    foreign key(tenant_id,objective_id,objective_version) references team_objective_revision(tenant_id,objective_id,version)
);
create index if not exists team_execution_scope on team_execution(tenant_id,project_id,unit_id,created_at);
create table if not exists team_execution_item (
    tenant_id varchar(64) not null, plan_id varchar(64) not null, task_id varchar(64) not null,
    step_no integer not null check(step_no between 1 and 8), primary key(tenant_id,plan_id,step_no),
    unique(tenant_id,task_id),
    foreign key(tenant_id,plan_id) references team_execution(tenant_id,id),
    foreign key(tenant_id,task_id) references team_task(tenant_id,id)
);
