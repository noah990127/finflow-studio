package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;

import static com.finflow.studio.teamops.TaskModels.*;
import static com.finflow.studio.teamops.TeamOrgService.*;
import static org.assertj.core.api.Assertions.*;

/** Two writers, two managers, five uninvolved colleagues and a member in another department. */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:releasecheck;MODE=PostgreSQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=30000",
        "finflow.auth.enabled=true","finflow.storage.root=./target/releasecheck","finflow.storage.provider=local",
        "finflow.teamops.scan-start-ms=3600000"
})
class TeamReleaseCheckTest extends TeamDatabaseTest {
    @Autowired TaskService tasks;
    @Autowired TeamOrgService org;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    private ActorContext.Scope session;
    private String tenant, unit, lead, owner, peer, outsider;
    private Task original;

    private static String id() { return UUID.randomUUID().toString(); }

    private String add(String name, String scope, String role) {
        String user = "u"+id();
        db.update("insert into user_account(username,password_hash,role,created_at) values(?,?,'USER',current_timestamp)",user,id());
        org.member(tenant,new EditMember(user,name,role,scope,"",List.of(),"",true,List.of(),0,id(),true));
        return user;
    }

    @BeforeEach void setup() {
        session = ActorContext.bind("default");
        tenant = org.create(new CreateTenant("月度经营复盘",id(),true)).id();
        unit = org.unit(tenant,new EditUnit(null,"采购","","DEPARTMENT",0,id(),true)).id();
        lead = add("主管",unit,"MANAGER");
        owner = add("负责人",unit,"MEMBER");
        peer = add("协作人",unit,"MEMBER");
        for (int i=1;i<=5;i++) add("同事"+i,unit,"MEMBER");
        var other = org.unit(tenant,new EditUnit(null,"售后","","DEPARTMENT",0,id(),true)).id();
        outsider = add("其他部门",other,"MEMBER");
        original = assign(owner);
    }

    @AfterEach void close() { session.close(); }

    private Task assign(String person) {
        var created = tasks.create(tenant,new Input("复核差异表","核对每笔订单",unit,"",null,List.of(),person,
                "default",List.of(peer),"P1",Instant.now().plus(3,ChronoUnit.DAYS),"原始凭证与报表一致",null,null,id(),true)).task();
        return act(person,created,command(created,"CLAIM",Map.of()));
    }

    private Command command(Task task,String action,Map<String,Object> input) {
        var fields = new HashMap<String,Object>(Map.of("action",action,"confirmed",true,"version",task.version,"requestId",id()));
        fields.putAll(input);
        return json.convertValue(fields,Command.class);
    }

    private Task act(String actor, Task task, Command c) {
        try (var ignored = ActorContext.bind(actor)) {
            return tasks.act(tenant,task.id,c).task();
        }
    }

    private Task update(String actor,Task t,int value,String note,String reason) {
        return act(actor,t,command(t,"PROGRESS",Map.of("progress",value,"note",note,"reason",reason)));
    }

    @Test void oneConcurrentWinnerAndNoSilentOverwriteAfterRefresh() throws Exception {
        var start = new CyclicBarrier(2);
        try (var executor = Executors.newFixedThreadPool(2)) {
            List<Future<String>> writes = new ArrayList<>();
            for (var actor : List.of(owner,peer)) writes.add(executor.submit(() -> {
                start.await(20,TimeUnit.SECONDS);
                try {
                    update(actor,original,actor.equals(peer)?75:80,"已核对原表","");
                    return "saved";
                } catch (IllegalStateException stale) {
                    assertThat(stale.getMessage()).contains("任务已更新");
                    return "stale";
                }
            }));
            assertThat(List.of(writes.getFirst().get(40,TimeUnit.SECONDS),writes.getLast().get(40,TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder("saved","stale");
        }
        var live = tasks.detail(tenant,original.id).task();
        assertThat(live.version).isEqualTo(original.version+1);
        assertThat(live.progress).isIn(75,80);
        assertThatThrownBy(() -> update(peer,live,25,"只核对了本人部分","区域重算"))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(() -> update(owner,live,25,"重算","  "))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("下调原因");
        assertThat(tasks.detail(tenant,live.id).task().version).isEqualTo(live.version);
        var repaired = update(owner,live,25,"当前进度 25%","剔除重复凭证");
        assertThat(repaired.progress).isEqualTo(25);
        var entry = tasks.detail(tenant,live.id).history().stream().filter(h->h.version()==repaired.version).findFirst().orElseThrow();
        assertThat(entry.reason()).isEqualTo("剔除重复凭证");
        try (var ignored = ActorContext.bind(outsider)) {
            assertThat(tasks.visible(tenant,live.id)).isFalse();
        }
    }

    @Test void contradictoryExplicitProgressCannotBecomeTheSharedBrief() {
        assertThatThrownBy(() -> update(owner,original,75,"当前进度：25%，还缺华南数据",""))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("进度不一致");
        var result = update(owner,original,75,"偏差率 25%，已核对华南数据","");
        assertThat(result.progress).isEqualTo(75);
        assertThat(result.version).isEqualTo(original.version+1);
    }

    private int notices(Task t) {
        return db.queryForObject("""
            select count(*) from team_notice n join team_event e on e.id=n.event_id and n.tenant_id=e.tenant_id
            where e.tenant_id=? and e.aggregate_id=? and e.action='REMIND'
            """,Integer.class,tenant,t.id);
    }

    @Test void noFalseReceiptForSelfOrInactivePerson() {
        var mine = assign(lead);
        try (var ignored = ActorContext.bind(lead)) {
            assertThat(tasks.detail(tenant,mine.id).task().actions).doesNotContain("REMIND");
            assertThatThrownBy(() -> act(lead,mine,command(mine,"REMIND",Map.of()))).isInstanceOf(AccessDeniedException.class);
        }
        db.update("update user_account set enabled=false where username=?",owner);
        assertThat(tasks.detail(tenant,original.id).task().actions).doesNotContain("REMIND");
        assertThatThrownBy(() -> act(lead,original,command(original,"REMIND",Map.of()))).isInstanceOf(AccessDeniedException.class);
        assertThat(notices(original)).isZero();
    }

    @Test void managerRetriesAndAnotherManagersIdenticalNudgeAreNotThreeNotifications() {
        var ask = command(original,"REMIND",Map.of("note","请补充差异凭证"));
        var prompted = act(lead,original,ask);
        assertThat(act(lead,original,ask).version).isEqualTo(prompted.version);
        var duplicate = command(prompted,"REMIND",Map.of("note"," 请补充  差异凭证 "));
        assertThatThrownBy(() -> act("default",prompted,duplicate)).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("已有相同催办");
        assertThat(notices(prompted)).isOne();
        var fresh = act("default",prompted,command(prompted,"REMIND",Map.of("note","补充截止时间为下午三点")));
        var progress = update(owner,fresh,55,"华南数据已齐","");
        var again = act(lead,progress,command(progress,"REMIND",Map.of("note","请补充差异凭证")));
        assertThat(notices(again)).isEqualTo(3);
        db.update("update team_activity set created_at=? where tenant_id=? and task_id=? and action='REMIND'",
                java.sql.Timestamp.from(Instant.now().minus(11,ChronoUnit.MINUTES)),tenant,original.id);
        act(lead,again,command(again,"REMIND",Map.of("note","请补充差异凭证")));
        assertThat(notices(again)).isEqualTo(4);
    }
}
