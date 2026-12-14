-- team_notice is an outbox written atomically with the event. A configured
-- provider keeps a separate record per notice. No email address is stored here.
create table if not exists team_mail_delivery (
    tenant_id varchar(64) not null, notice_id varchar(64) not null,
    recipient varchar(64) not null, template_version varchar(32) not null,
    payload_hash varchar(64) not null, state varchar(20) not null,
    attempts integer not null, next_attempt_at timestamp with time zone not null,
    result_code varchar(64) not null, provider_id varchar(128) not null,
    created_at timestamp with time zone not null, updated_at timestamp with time zone not null,
    primary key(tenant_id, notice_id),
    foreign key(tenant_id, notice_id) references team_notice(tenant_id,id),
    check(state in ('PENDING','SENDING','RETRY','ACCEPTED','SUPPRESSED','FAILED','UNCERTAIN'))
);
create index if not exists team_mail_poll on team_mail_delivery(tenant_id,state,next_attempt_at);
create index if not exists team_unread on team_notice(tenant_id,recipient,read_at,created_at,id);
create index if not exists team_late_milestone on team_milestone(tenant_id,completed,due_at,project_id);
