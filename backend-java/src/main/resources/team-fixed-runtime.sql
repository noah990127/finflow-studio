-- Pre-lease versions must be drained before upgrading. An unclaimed queue entry has no lease.
alter table assistant_run add column if not exists lease_token varchar(80);
alter table assistant_run add column if not exists lease_until timestamp with time zone;
alter table fixed_work_run add column if not exists lease_token varchar(80);
alter table fixed_work_run add column if not exists lease_until timestamp with time zone;
create index if not exists idx_assistant_queue_lease on assistant_run(status,lease_until,created_at);
create index if not exists idx_fixed_queue_lease on fixed_work_run(status,lease_until,created_at);
alter table assistant_run add column if not exists active_tool varchar(64);
