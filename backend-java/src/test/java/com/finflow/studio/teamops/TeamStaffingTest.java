package com.finflow.studio.teamops;

import com.finflow.studio.auth.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.*;
import java.util.*;

import static com.finflow.studio.teamops.TaskModels.*;
import static com.finflow.studio.teamops.TeamOrgService.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:team-staffing;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true", "finflow.storage.root=./target/team-staffing-storage",
        "finflow.teamops.scan-start-ms=3600000"
})
class TeamStaffingTest extends TeamDatabaseTest {
    @Autowired FixedAccountService accounts;
    @Autowired TeamOrgService org;
    @Autowired TaskService tasks;
    @Autowired TeamStaffing availability;
    @Autowired TeamInbox inbox;
    @Autowired JdbcTemplate db;
    @Autowired JsonMapper json;
    String tenant, dept, staff, manager, peer, outsider, project;
    ActorContext.Scope principal;
    Instant due = Instant.now().plus(Duration.ofDays(10));

    String key() { return UUID.randomUUID().toString(); }

    @BeforeEach void setup() {
        principal = ActorContext.bind("default");
        tenant = org.create(new CreateTenant("事业群",key(),true)).id();
        dept = org.unit(tenant,new EditUnit(null,"交付部","","DEPARTMENT",0,key(),true)).id();
        var second = org.unit(tenant,new EditUnit(null,"市场部","","DEPARTMENT",0,key(),true)).id();
        manager = enroll("主管",dept,"MANAGER");
        staff = enroll("小林",dept,"MEMBER");
        peer = enroll("大海",dept,"MEMBER");
        outsider = enroll("其他主管",second,"MANAGER");
        project = org.project(tenant,new EditProject("","数据迁移",dept,manager,"迁移记录","ACTIVE",
                List.of(staff,peer),null,due,List.of(),40,0,key(),true)).id();
    }

    @AfterEach void close() { principal.close(); }

    String enroll(String name, String unit, String role) {
        String username = accounts.accept(accounts.invite("u"+key(),false).token(),key());
        org.member(tenant,new EditMember(username,name,role,unit,"工程",List.of(),"",true,List.of(),0,key(),true));
        return username;
    }

    Task create(String owner, String projectId, List<String> collaborators) {
        return tasks.create(tenant,new Input("任务","说明",dept,projectId,null,List.of(),owner,manager,collaborators,
                "P1",due,"数据一致",null,null,key(),true)).task();
    }

    Command command(Task t, String action, Map<String,Object> fields) {
        var data = new HashMap<String,Object>(Map.of("action",action,"confirmed",true,"version",t.version,"requestId",key()));
        data.putAll(fields);
        return json.convertValue(data,Command.class);
    }

    Task act(Task t, String action, Map<String,Object> fields) {
        return tasks.act(tenant,t.id,command(t,action,fields)).task();
    }

    Page list(String filter) { return tasks.list(tenant,"","","",filter,"",false,1,10); }

    Task submit(Task task) {
        try (var ignored = ActorContext.bind(task.owner)) {
            return act(act(task,"CLAIM",Map.of()),"SUBMIT",Map.of("note","核对完毕","noEvidenceReason","现场核对"));
        }
    }

    TeamStaffing.Change leave(String deputy, long version) {
        return new TeamStaffing.Change("LEAVE",Instant.now().minusSeconds(60),due,deputy,dept,project,version,true,key());
    }

    @Test void ownerKeepsWorkingUntilASeparateManagerConfirmsAndCandidateClaims() {
        var original = create(staff,project,List.of(peer));
        Task pending;
        try (var ignored = ActorContext.bind(staff)) {
            var claimed = act(original,"CLAIM",Map.of());
            assertThatThrownBy(() -> act(claimed,"REQUEST_TRANSFER",Map.of())).isInstanceOf(IllegalArgumentException.class);
            var request = command(claimed,"REQUEST_TRANSFER",Map.of("reason","需交接"));
            var sent = tasks.act(tenant,claimed.id,request).task();
            assertThat(tasks.act(tenant,claimed.id,request).task().version).isEqualTo(sent.version);
            assertThat(sent.actions).contains("WITHDRAW_TRANSFER","PROGRESS").doesNotContain("EXTEND","REQUEST_TRANSFER");
            assertThatThrownBy(() -> act(sent,"APPROVE_TRANSFER",Map.of("owner",peer))).isInstanceOf(AccessDeniedException.class);
            pending = act(sent,"PROGRESS",Map.of("progress",35,"note","已核对一批"));
        }
        try (var ignored = ActorContext.bind(outsider)) {
            assertThat(list("MY_APPROVAL").total()).isZero();
            assertThatThrownBy(() -> act(pending,"DENY_TRANSFER",Map.of("reason","不允许"))).isInstanceOf(AccessDeniedException.class);
        }
        assertThat(list("MY_APPROVAL").items()).extracting(t -> t.id).containsExactly(original.id);
        assertThatThrownBy(() -> act(pending,"APPROVE_TRANSFER",Map.of("owner",outsider))).isInstanceOf(AccessDeniedException.class);
        var assigned = act(pending,"APPROVE_TRANSFER",Map.of("owner",peer));
        assertThat(assigned.status).isEqualTo("PENDING_CLAIM");
        assertThat(assigned.owner).isEqualTo(peer);
        assertThat(assigned.collaborators).isEmpty();
        assertThat(assigned.transferPending).isFalse();
        assertThat(assigned.progress).isEqualTo(35);
        assertThatThrownBy(() -> act(assigned,"HANDOVER",Map.of("reviewer",staff,"collaborators",List.of(),
                "reason","角色调整"))).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("独立验收人");
        assertThat(list("MY_APPROVAL").total()).isZero();
        try (var ignored = ActorContext.bind(peer)) {
            assertThat(act(assigned,"CLAIM",Map.of()).status).isEqualTo("IN_PROGRESS");
        }
        try (var ignored = ActorContext.bind(staff)) {
            assertThatThrownBy(() -> tasks.detail(tenant,original.id)).isInstanceOf(AccessDeniedException.class);
        }
    }

    @Test void blockedTransfersRemainVisibleAndCanBeWithdrawnOrDenied() {
        var t = create(staff,project,List.of());
        Task request;
        try (var ignored = ActorContext.bind(staff)) {
            var blocked = act(act(t,"CLAIM",Map.of()),"BLOCK",Map.of("reason","缺少账号"));
            var sent = act(blocked,"REQUEST_TRANSFER",Map.of("reason","请另派"));
            var withdrawn = act(sent,"WITHDRAW_TRANSFER",Map.of());
            assertThat(withdrawn.transferPending).isFalse();
            assertThat(withdrawn.lastNote).isEqualTo("缺少账号");
            request = act(withdrawn,"REQUEST_TRANSFER",Map.of("reason","请另派"));
        }
        assertThatThrownBy(() -> act(request,"DENY_TRANSFER",Map.of())).isInstanceOf(IllegalArgumentException.class);
        var denied = act(request,"DENY_TRANSFER",Map.of("reason","已联系管理员"));
        assertThat(denied.transferPending).isFalse();
        assertThat(denied.status).isEqualTo("BLOCKED");
        assertThat(denied.lastNote).isEqualTo("缺少账号");
    }

    @Test void scopedReviewCannotBeUsedAfterRevocationOrByTheOwnerOrCollaborator() {
        var target = submit(create(staff,project,List.of()));
        submit(create(staff,"",List.of()));
        submit(create("default",project,List.of()));
        submit(create(peer,project,List.of("default")));
        try (var ignored = ActorContext.bind(manager)) {
            assertThatThrownBy(() -> availability.change(tenant,leave(outsider,0))).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> availability.change(tenant,leave(staff,0))).isInstanceOf(AccessDeniedException.class);
            var request = leave("default",0);
            assertThat(availability.change(tenant,request).delegationValid()).isTrue();
            assertThat(availability.change(tenant,request).version()).isEqualTo(1);
            assertThatThrownBy(() -> availability.change(tenant,leave("default",0))).isInstanceOf(IllegalStateException.class);
            assertThat(availability.unavailable(tenant,Instant.now())).containsExactly(manager);
            assertThat(availability.unavailable(tenant,due.plusSeconds(1))).isEmpty();
        }
        assertThat(availability.current(tenant).state()).isEqualTo("AVAILABLE");
        assertThat(list("MY_REVIEW").items()).extracting(t -> t.id).containsExactly(target.id);
        assertThat(inbox.list("REVIEW",1,20).items()).extracting(TeamInbox.Item::id).containsExactly(target.id);
        assertThat(tasks.detail(tenant,target.id).task().actions).contains("ACCEPT","RETURN");
        try (var ignored = ActorContext.bind(manager)) {
            availability.change(tenant,new TeamStaffing.Change("AVAILABLE",null,null,null,null,null,1,true,key()));
        }
        assertThat(inbox.list("REVIEW",1,20).total()).isZero();
        assertThatThrownBy(() -> act(target,"ACCEPT",Map.of())).isInstanceOf(AccessDeniedException.class);
        try (var ignored = ActorContext.bind(manager)) { availability.change(tenant,leave("default",2)); }
        var accepted = act(target,"ACCEPT",Map.of());
        assertThat(accepted.reviewer).isEqualTo(manager);
        assertThat(tasks.detail(tenant,target.id).history().getFirst().actor()).isEqualTo("default");
        assertThat(db.queryForObject("select details from team_event where aggregate_id=? and action='ACCEPT'",
                String.class,target.id)).contains("onBehalfOf",manager);
    }

    @Test void managersSeeCapacityWithoutPrivateWindowAndExpiredAuthorityIsCheckedAgain() {
        var target = submit(create(staff,project,List.of()));
        try (var ignored = ActorContext.bind(staff)) {
            availability.change(tenant,leave("",0));
            assertThatThrownBy(() -> availability.capacity(tenant,dept,project,peer)).isInstanceOf(AccessDeniedException.class);
        }
        try (var ignored = ActorContext.bind(manager)) {
            assertThat(availability.capacity(tenant,dept,project,staff)).isEqualTo(new TeamStaffing.Capacity(true,1));
            assertThatThrownBy(() -> availability.capacity(tenant,dept,project,outsider)).isInstanceOf(AccessDeniedException.class);
            availability.change(tenant,leave("default",0));
        }
        assertThat(tasks.detail(tenant,target.id).task().delegatedReview).isTrue();
        db.update("update team_availability set ends_at=? where tenant_id=? and username=?",
                java.sql.Timestamp.from(Instant.now().minusSeconds(1)),tenant,manager);
        assertThat(inbox.list("REVIEW",1,20).total()).isZero();
        assertThatThrownBy(() -> act(target,"ACCEPT",Map.of())).isInstanceOf(AccessDeniedException.class);
    }

    @Test void reactivatingAPrincipalAccountDoesNotRestoreAnOldDelegation() {
        var task = submit(create(staff,project,List.of()));
        try (var ignored = ActorContext.bind(manager)) { availability.change(tenant,leave("default",0)); }
        assertThat(tasks.detail(tenant,task.id).task().delegatedReview).isTrue();
        accounts.setEnabled(manager,false);
        accounts.setEnabled(manager,true);
        assertThat(inbox.list("REVIEW",1,20).total()).isZero();
        assertThatThrownBy(() -> act(task,"ACCEPT",Map.of())).isInstanceOf(AccessDeniedException.class);
        try (var ignored = ActorContext.bind(manager)) {
            assertThat(availability.current(tenant).delegationValid()).isFalse();
        }
    }

    @Test void memberChangeInvalidatesDelegationAndInactiveOwnerCanBeReplacedAfterSubmission() {
        var target = submit(create(staff,project,List.of()));
        try (var ignored = ActorContext.bind(manager)) { availability.change(tenant,leave("default",0)); }
        org.member(tenant,new EditMember(manager,"主管2","MANAGER",dept,"",List.of(),"",true,List.of(),1,key(),true));
        assertThat(list("MY_REVIEW").total()).isZero();
        assertThatThrownBy(() -> act(target,"ACCEPT",Map.of())).isInstanceOf(AccessDeniedException.class);
        org.member(tenant,new EditMember(staff,"小林","MEMBER",dept,"",List.of(),"",false,List.of(),1,key(),true));
        assertThat(list("REASSIGN").items()).extracting(t -> t.id).containsExactly(target.id);
        var replacement = act(target,"ASSIGN",Map.of("owner",peer,"reason","岗位交接"));
        assertThat(replacement.status).isEqualTo("PENDING_CLAIM");
        assertThat(list("REASSIGN").items()).isEmpty();
    }
}
