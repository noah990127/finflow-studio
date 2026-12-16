-- Immutable method text per edition. Submission notes and output files stay with the source task.
create table if not exists team_playbook (
    tenant_id varchar(64) not null, id varchar(64) not null,
    task_id varchar(64) not null, task_version bigint not null, project_id varchar(64) not null,
    version integer not null check(version > 0),
    state varchar(16) not null check(state in ('PENDING','PUBLISHED','RETURNED','SUPERSEDED','WITHDRAWN')),
    title varchar(160) not null, scenario text not null, steps text not null, checks text not null, pitfalls text not null,
    author varchar(64) not null, created_at timestamp with time zone not null,
    reviewer varchar(64), reviewed_at timestamp with time zone, feedback text not null default '',
    valid_days integer not null check(valid_days between 1 and 365),
    expires_at timestamp with time zone, uses bigint not null default 0,
    primary key(tenant_id,id),
    unique(tenant_id,task_id,version),
    foreign key(tenant_id,task_id) references team_task(tenant_id,id),
    foreign key(tenant_id,project_id) references team_project(tenant_id,id),
    foreign key(tenant_id,author) references team_member(tenant_id,username),
    foreign key(tenant_id,reviewer) references team_member(tenant_id,username)
);
create index if not exists team_playbook_library on team_playbook(tenant_id,project_id,state,created_at);

-- Edition feedback uses existing event provenance and the original tasks, without shadow task records.
create index if not exists team_playbook_task_source on team_task(tenant_id,source_type,source_id);
create index if not exists team_playbook_plans on team_execution(tenant_id,method_id);
