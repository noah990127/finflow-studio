-- A missing deadline denotes a legacy interrupted attempt. Drain older workers before upgrading.
alter table spreadsheet_conversion_job add column if not exists lease_owner varchar(36);
alter table spreadsheet_conversion_job add column if not exists lease_until timestamp with time zone;
create index if not exists idx_spreadsheet_claim on spreadsheet_conversion_job(status,lease_until,updated_at);
