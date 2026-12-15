-- Outlook owns only the latest instance metadata. A cancellation keeps the ID
-- and version so a delayed delivery cannot resurrect the appointment.
create table if not exists team_outlook_event (
    tenant_id varchar(64) not null,
    external_id varchar(512) not null,
    organizer varchar(64) not null,
    employee_hash varchar(64) not null,
    version bigint not null check (version > 0),
    cancelled boolean not null,
    title varchar(200),
    starts_at timestamp with time zone,
    ends_at timestamp with time zone,
    time_zone varchar(64),
    primary key(tenant_id, external_id),
    foreign key(tenant_id, organizer) references team_member(tenant_id, username),
    check (cancelled or (title is not null and starts_at is not null and ends_at is not null
                         and ends_at > starts_at and time_zone is not null))
);
create index if not exists team_outlook_by_host on team_outlook_event(tenant_id, organizer, cancelled, starts_at);

-- No second copy of the transcript, participant list, title or publication state.
create table if not exists team_welink_import (
    tenant_id varchar(64) not null,
    external_id varchar(512) not null,
    meeting_id varchar(64) not null,
    employee_hash varchar(64) not null,
    calendar_id varchar(512),
    time_zone varchar(64) not null,
    primary key(tenant_id, external_id),
    unique(tenant_id, meeting_id),
    unique(tenant_id, calendar_id),
    foreign key(tenant_id, meeting_id) references team_meeting(tenant_id, id),
    foreign key(tenant_id, calendar_id) references team_outlook_event(tenant_id, external_id)
);

-- Existing installations can receive occurrences without a known series.
alter table team_outlook_event add column if not exists series_id varchar(512);

create index if not exists team_outlook_series_by_host
    on team_outlook_event(tenant_id,organizer,employee_hash,series_id,starts_at);

-- Keep a cleared binding's version to reject stale writes (including after a clear + rebind).
create table if not exists team_calendar_binding (
    tenant_id varchar(64) not null,
    organizer varchar(64) not null,
    employee_hash varchar(64) not null,
    kind varchar(8) not null check (kind in ('INSTANCE','SERIES')),
    target_id varchar(512) not null,
    project_id varchar(64),
    version bigint not null check (version > 0),
    primary key(tenant_id, organizer, employee_hash, kind, target_id),
    foreign key(tenant_id, organizer) references team_member(tenant_id, username),
    foreign key(tenant_id, project_id) references team_project(tenant_id, id)
);
