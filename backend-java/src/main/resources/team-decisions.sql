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
