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
