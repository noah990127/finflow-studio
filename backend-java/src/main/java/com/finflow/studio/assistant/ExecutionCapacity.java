package com.finflow.studio.assistant;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.RateLimitException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;

/** Daily admissions use shared storage. Crew concurrency also spans instances. */
@Service
public class ExecutionCapacity {
    private final JdbcClient jdbc;
    private final boolean enabled;
    private final int global, perUser, daily;
    private final Map<String,Integer> active=new HashMap<>();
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
    public synchronized boolean acquire(String kind,String actor) {
        if(!enabled) return true;
        var user=kind+":"+actor;
        if(active.getOrDefault(kind,0)>=global || active.getOrDefault(user,0)>=perUser) return false;
        active.merge(kind,1,Integer::sum);active.merge(user,1,Integer::sum);return true;
    }
    public synchronized void release(String kind,String actor) {
        if(!enabled) return;
        for(var key:new String[]{kind,kind+":"+actor}) active.computeIfPresent(key,(k,n)->n<=1?null:n-1);
    }
}
