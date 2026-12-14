-- TeamOps v1. All directory references use the tenant as part of the key.
-- An absent department is SQL NULL here and the empty string at API boundaries.
create table if not exists team_tenant (
    id varchar(64) primary key,
    name varchar(100) not null,
    revision bigint not null default 0,
    created_by varchar(64) not null references user_account(username),
    created_at timestamp with time zone not null,
    bootstrap_request varchar(128) not null,
    unique(created_by, bootstrap_request)
);

create table if not exists team_unit (
    tenant_id varchar(64) not null references team_tenant(id),
    id varchar(64) not null,
    parent_id varchar(64),
    name varchar(100) not null,
    kind varchar(20) not null check(kind in ('TEAM','DEPARTMENT')),
    version integer not null,
    primary key(tenant_id,id),
    foreign key(tenant_id,parent_id) references team_unit(tenant_id,id)
);
create index if not exists idx_team_unit_parent on team_unit(tenant_id,parent_id);

create table if not exists team_member (
    tenant_id varchar(64) not null references team_tenant(id),
    username varchar(64) not null references user_account(username),
    display_name varchar(80) not null,
    role varchar(16) not null check(role in ('ADMIN','LEADER','MANAGER','MEMBER')),
    unit_id varchar(64),
    position_name varchar(100) not null,
    manager varchar(64),
    enabled boolean not null,
    version integer not null,
    primary key(tenant_id,username),
    foreign key(tenant_id,unit_id) references team_unit(tenant_id,id),
    foreign key(tenant_id,manager) references team_member(tenant_id,username),
    check(role <> 'MANAGER' or unit_id is not null)
);
create index if not exists idx_team_member_login on team_member(username,enabled,tenant_id);
create index if not exists idx_team_member_unit on team_member(tenant_id,unit_id,role);
create table if not exists team_affiliation (
    tenant_id varchar(64) not null,
    username varchar(64) not null,
    unit_id varchar(64) not null,
    primary key(tenant_id,username,unit_id),
    foreign key(tenant_id,unit_id) references team_unit(tenant_id,id),
    foreign key(tenant_id,username) references team_member(tenant_id,username)
);
create index if not exists idx_team_affiliation_unit on team_affiliation(tenant_id,unit_id,username);
create table if not exists team_skill (
    tenant_id varchar(64) not null,
    username varchar(64) not null,
    skill varchar(40) not null,
    primary key(tenant_id,username,skill),
    foreign key(tenant_id,username) references team_member(tenant_id,username)
);

create table if not exists team_project (
    tenant_id varchar(64) not null references team_tenant(id),
    id varchar(64) not null,
    name varchar(150) not null,
    unit_id varchar(64),
    owner varchar(64) not null,
    goal text not null,
    status varchar(20) not null check(status in ('PLANNED','ACTIVE','PAUSED','COMPLETED','ARCHIVED')),
    start_at timestamp with time zone,
    due_at timestamp with time zone,
    planned_progress integer not null check(planned_progress between 0 and 100),
    version integer not null,
    primary key(tenant_id,id),
    foreign key(tenant_id,unit_id) references team_unit(tenant_id,id),
    foreign key(tenant_id,owner) references team_member(tenant_id,username)
);
create index if not exists idx_team_project_unit on team_project(tenant_id,unit_id);
create table if not exists team_project_member (
    tenant_id varchar(64) not null,
    project_id varchar(64) not null,
    username varchar(64) not null,
    primary key(tenant_id,project_id,username),
    foreign key(tenant_id,project_id) references team_project(tenant_id,id),
    foreign key(tenant_id,username) references team_member(tenant_id,username)
);
create index if not exists idx_team_project_member_user on team_project_member(tenant_id,username,project_id);
create table if not exists team_milestone (
    tenant_id varchar(64) not null,
    project_id varchar(64) not null,
    ordinal integer not null,
    name varchar(120) not null,
    due_at timestamp with time zone not null,
    completed boolean not null,
    primary key(tenant_id,project_id,ordinal),
    foreign key(tenant_id,project_id) references team_project(tenant_id,id)
);

-- Only administrative history may contain directory snapshots. Public events contain references.
create table if not exists team_org_history (
    tenant_id varchar(64) not null references team_tenant(id),
    kind varchar(20) not null,
    aggregate_id varchar(64) not null,
    version integer not null,
    actor varchar(64) not null,
    effective_at timestamp with time zone not null,
    snapshot text not null,
    primary key(tenant_id,kind,aggregate_id,version),
    foreign key(tenant_id,actor) references team_member(tenant_id,username)
);

alter table team_tenant add column if not exists directory_revision bigint not null default 0;

-- Participating departments describe coordination only. They confer no membership or task visibility.
alter table team_project add column if not exists description text not null default '';
alter table team_project add column if not exists project_type varchar(60) not null default '';
alter table team_project add column if not exists priority varchar(2) not null default 'P2';
alter table team_project add column if not exists risk_notes text not null default '';
alter table team_project add column if not exists acceptance text not null default '';
create table if not exists team_project_participant (
    tenant_id varchar(64) not null,
    project_id varchar(64) not null,
    unit_id varchar(64) not null,
    primary key(tenant_id,project_id,unit_id),
    foreign key(tenant_id,project_id) references team_project(tenant_id,id),
    foreign key(tenant_id,unit_id) references team_unit(tenant_id,id)
);
