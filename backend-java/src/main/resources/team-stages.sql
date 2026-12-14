-- The stage ledger never changes a task's self-reported progress or its overall acceptance.
create table if not exists team_stage_plan (
    tenant_id varchar(64) not null,
    task_id varchar(64) not null,
    version bigint not null check (version > 0),
    primary key(tenant_id,task_id),
    foreign key(tenant_id,task_id) references team_task(tenant_id,id)
);

create table if not exists team_stage (
    tenant_id varchar(64) not null,
    task_id varchar(64) not null,
    position_no integer not null check(position_no between 1 and 10),
    title varchar(240) not null,
    weight integer not null check(weight between 1 and 100),
    status varchar(16) not null check(status in ('OPEN','SUBMITTED','RETURNED','VERIFIED')),
    submitted_by varchar(64),
    evidence_task_id varchar(64),
    evidence_version bigint,
    reason varchar(2000) not null default '',
    primary key(tenant_id,task_id,position_no),
    foreign key(tenant_id,task_id) references team_stage_plan(tenant_id,task_id),
    foreign key(tenant_id,evidence_task_id,evidence_version) references team_activity(tenant_id,task_id,version),
    check ((status='OPEN' and submitted_by is null and evidence_task_id is null and evidence_version is null)
        or (status<>'OPEN' and submitted_by is not null and evidence_task_id is not null and evidence_version is not null))
);

-- One append-only row per plan version. Evidence points to immutable task history, never a private project.
create table if not exists team_stage_event (
    tenant_id varchar(64) not null,
    task_id varchar(64) not null,
    version bigint not null,
    task_version bigint not null,
    position_no integer,
    action varchar(16) not null check(action in ('PLAN','SUBMIT','VERIFY','RETURN')),
    actor varchar(64) not null,
    created_at timestamp with time zone not null,
    evidence_task_id varchar(64),
    evidence_version bigint,
    reason varchar(2000) not null,
    verified_progress integer not null check(verified_progress between 0 and 100),
    primary key(tenant_id,task_id,version),
    foreign key(tenant_id,task_id) references team_stage_plan(tenant_id,task_id),
    foreign key(tenant_id,task_id,position_no) references team_stage(tenant_id,task_id,position_no),
    foreign key(tenant_id,task_id,task_version) references team_activity(tenant_id,task_id,version),
    foreign key(tenant_id,evidence_task_id,evidence_version) references team_activity(tenant_id,task_id,version)
);
