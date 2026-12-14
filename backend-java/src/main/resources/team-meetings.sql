-- V1: an intake result remains a suggestion. Only a human confirmation can publish minutes.
create table if not exists team_intake_run (
  id varchar(64) primary key, tenant_id varchar(64) not null references team_tenant(id),
  actor varchar(64) not null, request_id varchar(128) not null, mode varchar(16) not null,
  model_name varchar(160) not null, model_hash varchar(128) not null, prompt_version varchar(32) not null,
  input_hash varchar(128) not null, result_json text not null,
  elapsed_ms bigint not null, created_at timestamp with time zone not null,
  unique (tenant_id,id), unique (tenant_id,actor,request_id)
);
create table if not exists team_meeting (
  id varchar(64) primary key, tenant_id varchar(64) not null references team_tenant(id),
  host varchar(64) not null, title varchar(200) not null, agenda text not null,
  unit_id varchar(64) not null, project_id varchar(64) not null,
  held_at timestamp with time zone not null, created_at timestamp with time zone not null,
  status varchar(16) not null check (status in ('DRAFT','CONFIRMED')), version integer not null,
  transcript text not null, transcript_version integer not null, consent boolean not null,
  file_location text not null, file_hash varchar(128) not null, file_bytes bigint not null,
  media_type varchar(128) not null, retention_until timestamp with time zone,
  foreign key (tenant_id,id) references team_intake_run(tenant_id,id), unique(tenant_id,id)
);
create index if not exists team_meeting_host on team_meeting(tenant_id,host,created_at);
create index if not exists team_meeting_retention on team_meeting(retention_until);
create table if not exists team_meeting_participant (
  tenant_id varchar(64) not null, meeting_id varchar(64) not null, username varchar(64) not null,
  primary key(tenant_id,meeting_id,username),
  foreign key(tenant_id,meeting_id) references team_meeting(tenant_id,id)
);
create index if not exists team_meeting_by_member on team_meeting_participant(tenant_id,username,meeting_id);
create table if not exists team_meeting_segment (
  id varchar(64) primary key, tenant_id varchar(64) not null, meeting_id varchar(64) not null,
  ordinal_no integer not null, speaker varchar(100) not null, at_label varchar(32) not null,
  transcript text not null, unique(tenant_id,meeting_id,ordinal_no), unique(tenant_id,meeting_id,id),
  foreign key(tenant_id,meeting_id) references team_meeting(tenant_id,id)
);
create table if not exists team_meeting_minutes (
  tenant_id varchar(64) not null, meeting_id varchar(64) not null, version integer not null,
  minutes_json text not null, actor varchar(64) not null, created_at timestamp with time zone not null,
  primary key(tenant_id,meeting_id,version),
  foreign key(tenant_id,meeting_id) references team_meeting(tenant_id,id)
);
