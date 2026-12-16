package com.finflow.studio.assistant;
import com.finflow.studio.auth.RateLimitException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import java.time.LocalDate;
import java.time.ZoneOffset;

/** Shared, per-kind concurrency limits and daily admissions. */
@Service
public class ExecutionCapacity {
    private final JdbcClient jdbc;
    private final boolean enabled;
    private final int global, perUser, daily;
    public ExecutionCapacity(JdbcClient jdbc,
            @Value("${finflow.limits.enabled:${finflow.auth.enabled:true}}") boolean enabled,
            @Value("${finflow.limits.concurrent-per-kind:4}") int global,
            @Value("${finflow.limits.concurrent-per-user-per-kind:1}") int perUser,
            @Value("${finflow.limits.daily-runs-per-user:200}") int daily) {
        this.jdbc=jdbc;this.enabled=enabled;this.global=Math.max(1,global);this.perUser=Math.max(1,perUser);this.daily=Math.max(1,daily);
    }
    public void admit(String actor) {
        if(!enabled) return;
        var day=LocalDate.now(ZoneOffset.UTC).toString();
        var updated=jdbc.sql("update user_account set usage_count=case when usage_day=:day then usage_count+1 else 1 end,usage_day=:day where username=:actor and enabled=true and (usage_day<>:day or usage_count<:maximum)")
            .param("day",day).param("actor",actor).param("maximum",daily).update();
        if(updated!=1) throw new RateLimitException("今日执行额度已用完或账号已停用，请稍后再试或联系维护人员");
    }
    /** Serialize only new crew admissions, inside the same transaction as the new lease. */
    void reserveCrew(String actor) {
        if (!enabled) return;
        jdbc.sql("select id from assistant_crew_capacity where id=1 for update").query(Integer.class).single();
        boolean room = jdbc.sql("""
                select count(*),count(case when owner_id=? then 1 end) from assistant_crew_run
                where status='RUNNING' and lease_until>current_timestamp
                """).param(actor).query((rs,i)->rs.getLong(1)<global && rs.getLong(2)<perUser).single();
        if (!room) throw new RateLimitException("已有 AI 协作正在处理，请稍后再试");
    }
    public int getGlobal() { return enabled ? global : Integer.MAX_VALUE; }
    public int getPerUser() { return enabled ? perUser : Integer.MAX_VALUE; }

    /** Call inside the transaction that acquires the lease. No lock is held while a job runs. */
    boolean available(boolean fixed, String actor) {
        if (!enabled) return true;
        jdbc.sql("select id from assistant_crew_capacity where id=1 for update").query(Integer.class).single();
        return jdbc.sql(fixed ? """
                select count(*), count(case when coalesce(nullif(r.actor_id,''),s.default_user_id)=? then 1 end)
                from fixed_work_run r join assistant_session s on s.id=r.session_id
                where r.status in ('RUNNING','CANCEL_REQUESTED') and r.lease_until>current_timestamp
                """ : """
                select count(*), count(case when s.default_user_id=? then 1 end)
                from assistant_run r join assistant_session s on s.id=r.session_id
                where r.status='RUNNING' and r.lease_until>current_timestamp
                """).param(actor).query((rs,i)->rs.getLong(1)<global && rs.getLong(2)<perUser).single();
    }
}
