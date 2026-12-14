-- A checkpoint is local to the reader. Only new task events are sequenced,
-- never guess the order of legacy events from their wall clock timestamps.
alter table team_event add column if not exists change_revision bigint;
create index if not exists team_changes on team_event(tenant_id,kind,change_revision);
create index if not exists team_downstream on team_dependency(tenant_id,depends_on,task_id);
create table if not exists team_checkpoint (
    tenant_id varchar(64) not null references team_tenant(id),
    username varchar(64) not null,
    revision bigint not null,
    marked_at timestamp with time zone not null,
    primary key(tenant_id,username)
);

-- At most one attempt per actor and request. Never record prompts, questions or model output.
create table if not exists team_decision_inference (
    tenant_id varchar(64) not null, actor varchar(64) not null, request_id varchar(128) not null,
    task_id varchar(64) not null, task_version bigint not null,
    model_hash varchar(128) not null, outcome varchar(32) not null,
    started_at timestamp with time zone not null, finished_at timestamp with time zone,
    primary key(tenant_id,actor,request_id),
    foreign key(tenant_id,task_id) references team_task(tenant_id,id)
);

-- In-app, independently reviewed digests. No mail outbox and no client supplied snapshot text.
create table if not exists team_publication (
    tenant_id varchar(64) not null, id varchar(64) not null,
    author varchar(64) not null, reviewer varchar(64) not null,
    status varchar(16) not null check (status in ('PENDING','PUBLISHED','REJECTED','WITHDRAWN')),
    facts_json text not null,
    created_at timestamp with time zone not null, updated_at timestamp with time zone not null,
    primary key (tenant_id,id),
    check (author <> reviewer),
    foreign key (tenant_id,author) references team_member(tenant_id,username),
    foreign key (tenant_id,reviewer) references team_member(tenant_id,username)
);
create index if not exists team_publication_by_author on team_publication(tenant_id,author,updated_at);
create index if not exists team_publication_review on team_publication(tenant_id,reviewer,status,updated_at);
create table if not exists team_publication_reader (
    tenant_id varchar(64) not null, publication_id varchar(64) not null,
    username varchar(64) not null, read_at timestamp with time zone,
    primary key (tenant_id,publication_id,username),
    foreign key (tenant_id,publication_id) references team_publication(tenant_id,id),
    foreign key (tenant_id,username) references team_member(tenant_id,username)
);
create index if not exists team_publication_for_reader on team_publication_reader(tenant_id,username,read_at);
