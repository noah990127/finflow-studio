-- A schedule cursor and its frozen run commit together. Legacy in-flight records have no owner.
alter table workflow_run add column if not exists scheduled_for timestamp with time zone;
alter table workflow_definition add column if not exists schedule_checked_at timestamp with time zone;
alter table workflow_run add column if not exists execution_actor varchar(100) not null default '';
alter table workflow_run add column if not exists parent_run_id varchar(64) not null default '';
alter table workflow_run add column if not exists lease_token varchar(64) not null default '';
alter table workflow_run add column if not exists lease_until timestamp with time zone;
alter table workflow_run add column if not exists execution_deadline timestamp with time zone;
create unique index if not exists workflow_one_occurrence on workflow_run(workflow_id,scheduled_for);
create index if not exists workflow_lease on workflow_run(status,lease_until);
create index if not exists workflow_queue on workflow_run(status,created_at,id);
create index if not exists workflow_parent on workflow_run(parent_run_id);
create index if not exists workflow_active on workflow_run(workflow_id,status);
alter table business_automation add column if not exists dispatch_revision bigint not null default 0;
alter table business_automation add column if not exists checked_at timestamp with time zone;
create index if not exists business_due on business_automation(enabled,next_at,checked_at);
create index if not exists business_active_fire on business_automation(active_fire,checked_at);
