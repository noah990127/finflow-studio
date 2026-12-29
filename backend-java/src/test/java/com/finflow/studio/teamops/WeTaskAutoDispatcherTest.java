package com.finflow.studio.teamops;

import com.finflow.studio.assistant.AgentCrewCatalog;
import com.finflow.studio.assistant.WebObjective;
import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.teamops.WeTaskAutoDispatcher.Grant;
import com.finflow.studio.teamops.WeTaskInbox.Todo;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Exercise the durable lanes directly, including the router's self-contained arithmetic path. */
@SpringBootTest(properties={
        "spring.datasource.url=jdbc:h2:mem:wt-auto;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.default-username=host","finflow.auth.default-password=auto-test-password",
        "finflow.teamops.scan-start-ms=3600000","finflow.storage.root=./target/wetask-auto",
        "finflow.worker.base-url=http://127.0.0.1:1"})
@Transactional
class WeTaskAutoDispatcherTest extends TeamDatabaseTest {
    private static String id() { return UUID.randomUUID().toString(); }
    private static final String TOKEN=id(), AUTH="Bearer "+TOKEN, ORG="north";
    private static final List<String> BOTH=List.of("PROGRESS","SUBMIT");
    private static final WeTaskAutomation.Settings ENABLE=new WeTaskAutomation.Settings(ORG,true,true);
    @Autowired JdbcTemplate db;
    @Autowired WeTaskAutoDispatcher dispatcher;
    @Autowired WeTaskAutomation automation;
    @Autowired WeTaskAutomationGuard guard;
    @Autowired WeTaskInbox inbox;
    @Autowired WeTaskPersonalActions actions;
    @Autowired AgentCrewCatalog members;
    private ActorContext.Scope login;

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry registry) throws IOException {
        var file=Files.createTempFile("auto-actions",".json");
        file.toFile().deleteOnExit();
        Files.writeString(file,"""
                {"tenants":{"north":{"wetaskToken":"%s","wetaskWorkspace":true,"people":{"host":{"employeeId":"001"}}}}}
                """.formatted(TOKEN));
        registry.add("finflow.teamops.connectors",file::toString);
    }

    @BeforeEach void init() {
        login=ActorContext.bind("host");
        db.update("insert into team_tenant(id,name,created_by,created_at,bootstrap_request) values(?,?,?,current_timestamp,?)",
                ORG,"测试","host",id());
        db.update("""
                insert into team_member(tenant_id,username,display_name,role,position_name,enabled,version)
                values(?,'host','员工','MEMBER','',true,1)
                """,ORG);
    }

    @AfterEach void close() { login.close(); }

    private AgentCrewCatalog.Crew addMember() {
        return members.save(new AgentCrewCatalog.Crew(null,"金额复核员",0,
                List.of(new AgentCrewCatalog.Role("金额复核员","核对采购费用、计算金额并撰写核查报告"))));
    }

    private Todo ticket(String project,String code,int progress,List<String> permissions) {
        return new Todo(code,project,"001","项目","复核采购费用","进行中","P2",progress,null,7L,
                "请核对采购费用 23 元和 28 元的合计，撰写一份 Word 核查报告。",permissions);
    }

    private Todo ticket(String code) { return ticket("B",code,0,BOTH); }

    /** Enabling is enough to request the first inbox snapshot. No browser opens the inbox. */
    private String requestRead() {
        addMember();
        automation.settings(ENABLE);
        automation.settings(ENABLE);
        var grants=dispatcher.grants(5);
        assertThat(grants).hasSize(1);
        assertThat(dispatcher.grants(5)).isEmpty();
        dispatcher.discover(grants.getFirst());
        var lease=(WeTaskInbox.Claim)inbox.claim(ORG,AUTH);
        assertThat(lease.employeeId()).isEqualTo("001");
        return lease.leaseId();
    }

    private Grant snapshot(List<Todo> items) {
        String lease=requestRead();
        inbox.receipt(ORG,AUTH,new WeTaskInbox.Receipt(lease,"READY","001",1,items));
        var grant=dispatcher.grants(1).getFirst();
        dispatcher.discover(grant);
        return grant;
    }

    private List<String> states() {
        return db.queryForList("select state from team_wetask_auto_job order by project_key,external_id",String.class);
    }

    @Test void transferringATicketAwayAndBackDoesNotRestoreAnOldApproval() {
        snapshot(List.of(ticket("move")));
        db.update("update team_wetask_auto_job set state='REVIEW'");
        assertThat(inbox.inbox(Map.of("reviewOnly",true)).reviews()).isEqualTo(1);
        for (var items:List.of(List.<Todo>of(),List.of(ticket("move")))) {
            db.update("update team_wetask_todo_read set state='CHECKING',next_page=1");
            var lease=(WeTaskInbox.Claim)inbox.claim(ORG,AUTH);
            inbox.receipt(ORG,AUTH,new WeTaskInbox.Receipt(lease.leaseId(),"READY","001",1,items));
            assertThat(inbox.inbox(Map.of()).reviews()).isZero();
        }
        assertThat(states()).containsExactly("MANUAL");
    }

    @Autowired WeTaskResearch research;
    @Autowired CrewSystems systems;
    @Autowired TeamDevices devices;
    @org.springframework.test.context.bean.override.mockito.MockitoBean WeTaskBrowserReader browser;

    @Test void accountPairedComputerCanOnlyReadMinutesForALiveAuthorizedAssignment() {
        snapshot(List.of(new Todo("check","B","001","项目","周报","进行中","P2",0,null,7L,
                "查《星云》会议纪要，整理费用说明。",BOTH)));
        var item=inbox.requireCurrent(ORG,"B","check",7L);
        var member=members.list().getFirst();
        var work=db.queryForObject("select id from team_wetask_auto_job",String.class);
        var decision=new com.finflow.studio.assistant.WeTaskCrewRouter.Decision(member,"核实","docx",List.of("MINUTES"));
        db.update("update team_wetask_auto_policy set tools='MINUTES'");
        research.plan(work,item,decision);
        db.update("update team_wetask_auto_job set state='GATHERING',planned_tools='MINUTES',member_id=?,member_version=?",
                member.id(),member.version());
        String secret=TeamDevices.hash(id()).substring(0,43);
        var paired=devices.pair(new TeamDevices.Enrol(devices.pairing("personal","CLI").code(),"本机",secret,
                List.of("LIST","IMPORT"),List.of(),"CLI",true));
        var disabled=new TeamDevices.Grants(false,false,true,0);
        devices.approve("personal",paired.deviceId(),paired.fingerprint(),disabled);
        var original=new TeamDeviceQueue.Claim("ACTIVE",null,disabled);
        var auth="Bearer "+paired.deviceId()+"."+secret;
        assertThat(research.minutes(auth,original).job()).isNull();
        devices.permissions("personal",paired.deviceId(),paired.fingerprint(),new TeamDevices.Grants(true,false,true,1));
        var lease=research.minutes(auth,original).job();
        assertThat(lease.kind()).isEqualTo("MINUTES");
        assertThat(lease.input()).containsExactlyEntriesOf(Map.of("keyword","星云"));
        assertThat(research.minutes(auth,original).job()).isNull();
        var result=new TeamDeviceResults.Receipt(lease.id(),lease.lease(),"SUCCESS",
                new tools.jackson.databind.ObjectMapper().valueToTree(Map.of("text","星云项目费用通过审核")));
        assertThat(research.minutesReceipt(auth,result)).isTrue();
        db.update("update team_wetask_auto_job set state='RUNNING'");
        assertThat(research.inputs(work).values()).singleElement().asString().contains("星云项目费用通过审核");
        db.update("update team_member set version=version+1 where username='host' and tenant_id=?",ORG);
        assertThatThrownBy(()->research.minutesReceipt(auth,result)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->research.inputs(work)).isInstanceOf(AccessDeniedException.class);
        assertThat(devices.authenticate(auth,false).active()).isTrue();
    }

    @Test void rememberedNativeRouteNeedsItsOwnAutomaticGrantAndFreshEvidenceThroughLearning() {
        var current=new Todo("check","B","001","项目","复核采购费用","进行中","P2",0,null,7L,
                "请核对采购费用 23 元和 28 元的合计，查《星云》WeTask 工单。",BOTH);
        var related=new Todo("ref","A","001","其他项目","星云已核实","进行中","P2",0,null,3L,
                "不向技能复制这段描述",List.of());
        snapshot(List.of(current,related));
        var code=devices.pairing(ORG,"CLI");
        var device=devices.pair(new TeamDevices.Enrol(code.code(),"本机",TeamDevices.hash(id()).substring(0,43),
                List.of("LIST","IMPORT"),List.of(),"CLI",true));
        devices.approve(ORG,device.deviceId(),device.fingerprint(),new TeamDevices.Grants(false,false,true,0));
        var before=systems.list(ORG).revision();
        var library=systems.save(ORG,new CrewSystems.Save(before,true,device.deviceId(),1L,
                "我的工单","查看项目工单","WETASK","",List.of("WETASK"),null));
        // A saved system does not give autonomous assignments access to it.
        dispatcher.process(dispatcher.jobs(1,false).getFirst());
        assertThat(states()).containsExactly("MANUAL");
        assertThat(db.queryForList("select * from team_wetask_material")).isEmpty();
        var memory=List.of(WebObjective.MEMORY);
        assertThatThrownBy(()->automation.settings(new WeTaskAutomation.Settings(ORG,true,true,memory,before,revision())))
                .isInstanceOf(IllegalStateException.class);
        automation.settings(new WeTaskAutomation.Settings(ORG,true,true,memory,library.revision(),revision()));
        var policy=guard.permissions(ORG,"host",guard.identity(ORG));
        assertThat(policy.names()).containsExactly(WebObjective.MEMORY);
        assertThat(policy.url()).isEqualTo(library.revision());
        automation.retry(new WeTaskAutomation.Stop(ORG,"B","check",7L,true));
        var job=dispatcher.jobs(1,false).getFirst();
        dispatcher.process(job);
        assertThat(states()).containsExactly("GATHERING");
        dispatcher.process(dispatcher.jobs(1,false).getFirst());
        assertThat(states()).containsExactly("QUEUED");
        String manifest=db.queryForObject("select memory_manifest from team_wetask_material",String.class);
        String site=library.systems().getFirst().id();
        assertThat(manifest).contains(site,library.revision()).doesNotContain("星云","其他项目","采购费用",related.description());
        assertThat(db.queryForObject("select proof from team_wetask_material",String.class))
                .isEqualTo("memory:"+TeamDevices.hash(manifest));
        assertThat(systems.list(ORG).skills()).isEmpty();
        assertThatThrownBy(()->research.inputs(job.id())).isInstanceOf(AccessDeniedException.class);
        db.update("update team_wetask_auto_job set state='RUNNING' where id=?",job.id());
        assertThat(research.inputs(job.id()).values()).singleElement().asString()
                .contains("星云已核实").doesNotContain(related.description());
        db.update("update team_wetask_material set memory_manifest='{}'");
        assertThatThrownBy(()->research.learn(job.id())).isInstanceOf(AccessDeniedException.class);
        assertThat(systems.list(ORG).skills()).isEmpty();
        db.update("update team_wetask_material set memory_manifest=?",manifest);
        research.learn(job.id());
        assertThat(systems.list(ORG).skills()).singleElement().satisfies(skill->{
            assertThat(skill.systems()).containsExactly(site);
            assertThat(skill.uses()).isEqualTo(1);
        });
        systems.remove(ORG,new CrewSystems.Change(library.revision(),true,site));
        assertThatThrownBy(()->research.inputs(job.id())).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->research.learn(job.id())).isInstanceOf(IllegalStateException.class);
        assertThat(systems.list(ORG).skills()).isEmpty();
        verifyNoInteractions(browser);
    }

    @Test void unattendedDownloadNeedsASpecificTargetAndCannotBeIntroducedByTheRouter() {
        var ticket=new Todo("check","B","001","项目","周报","进行中","P2",0,null,7L,"下载附件",BOTH);
        snapshot(List.of(ticket));
        var id=db.queryForObject("select id from team_wetask_auto_job",String.class);
        var member=members.list().getFirst();
        db.update("update team_wetask_auto_policy set tools=?,browser_url=?",
                com.finflow.studio.assistant.CrewPlan.encodeTools(com.finflow.studio.assistant.CrewPlan.TOOLS),
                "https://reports.example.org/weekly");
        var item=inbox.requireCurrent(ORG,"B","check",7L);
        for (var kind:List.of("BROWSER_DOWNLOAD","BROWSER_SUBMIT","BROWSER_FORM")) {
            assertThatThrownBy(()->research.plan(id,item,new com.finflow.studio.assistant.WeTaskCrewRouter.Decision(
                    member,"测试","xlsx",List.of(kind)))).isInstanceOf(WeTaskResearch.Incomplete.class);
        }
        assertThat(db.queryForList("select * from team_wetask_material")).isEmpty();
        verifyNoInteractions(browser);
    }

    @Test void dynamicGrantMustCoverEveryStepAndALostUploadReceiptStopsTheRun() {
        String instruction="搜索：星云\n读取页面\n上传文件：项目附件";
        var current=new Todo("check","B","001","项目","周报","进行中","P2",0,null,7L,instruction,BOTH);
        snapshot(List.of(current));
        var item=inbox.requireCurrent(ORG,"B","check",7L);
        var member=members.list().getFirst();
        var id=db.queryForObject("select id from team_wetask_auto_job",String.class);
        String url="https://reports.example.org/weekly";
        var choice=new com.finflow.studio.assistant.WeTaskCrewRouter.Decision(member,"测试","xlsx",List.of("BROWSER_INTERACT"));
        db.update("update team_wetask_auto_policy set tools='B_I,BROWSER',browser_url=?",url);
        assertThatThrownBy(()->research.plan(id,item,choice)).isInstanceOf(WeTaskResearch.Incomplete.class);
        assertThat(db.queryForList("select * from team_wetask_material")).isEmpty();
        db.update("update team_wetask_auto_policy set tools='B_I,BROWSER,B_U'");
        research.plan(id,item,choice);
        db.update("update team_wetask_auto_job set state='GATHERING',planned_tools='B_I',member_id=?,member_version=?",
                member.id(),member.version());
        doAnswer(call->{
            Runnable verify=call.getArgument(6);
            verify.run();
            java.util.function.Consumer<String> progress=call.getArgument(7);
            progress.accept("正在确认上传");
            assertThat(db.queryForObject("select browser_dispatched from team_wetask_auto_job",Boolean.class)).isTrue();
            assertThat(db.queryForObject("select reason from team_wetask_auto_job",String.class)).isEqualTo("正在确认上传");
            throw new IllegalStateException("结果未知");
        }).when(browser).interact(eq(ORG),eq(url),eq(id),eq("周报\n"+instruction),anyList(),isNull(),any(),any());
        dispatcher.process(dispatcher.jobs(1,false).getFirst());
        assertThat(states()).containsExactly("MANUAL");
        assertThat(db.queryForObject("select retryable from team_wetask_auto_job",Boolean.class)).isFalse();
        assertThatThrownBy(()->automation.retry(new WeTaskAutomation.Stop(ORG,"B","check",7L,true)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(mockingDetails(browser).getInvocations()).hasSize(1);
    }

    @Test void optedInGoalUsesOneLiveLeaseAndNeverReplaysAWebsiteAfterAnUncertainResponse() {
        String text="查项目门户里的星云进度，下载两份明细，做一份简报";
        snapshot(List.of(new Todo("check","B","001","项目","周报","进行中","P2",0,null,7L,text,BOTH)));
        var id=db.queryForObject("select id from team_wetask_auto_job",String.class);
        var item=inbox.requireCurrent(ORG,"B","check",7L);
        var member=members.list().getFirst();
        var choice=new com.finflow.studio.assistant.WeTaskCrewRouter.Decision(member,"测试","docx",List.of("BROWSER_GOAL"));
        String url="https://reports.example.org/weekly#/portal";
        db.update("update team_wetask_auto_policy set tools='G',browser_url=?",url);
        assertThatThrownBy(()->research.plan(id,item,choice)).isInstanceOf(WeTaskResearch.Incomplete.class);
        db.update("update team_wetask_auto_policy set tools='G,B_DOWNLOAD'");
        research.plan(id,item,choice);
        db.update("update team_wetask_auto_job set state='GATHERING',planned_tools='G',member_id=?,member_version=?",
                member.id(),member.version());
        doAnswer(call->{
            Runnable check=call.getArgument(6);
            java.util.function.Consumer<String> progress=call.getArgument(7);
            for (int i=0;i<22;i++) {
                check.run();
                progress.accept("查看第 "+(i+1)+" 页");
            }
            assertThat(db.queryForObject("select reason from team_wetask_auto_job",String.class)).isEqualTo("查看第 22 页");
            assertThat(db.queryForObject("select browser_dispatched from team_wetask_auto_job",Boolean.class)).isTrue();
            throw new IllegalStateException("结果不明");
        }).when(browser).pursue(eq(ORG),eq(url),eq(id),eq("周报\n"+text),anyList(),isNull(),any(),any());
        dispatcher.process(dispatcher.jobs(1,false).getFirst());
        assertThat(states()).containsExactly("MANUAL");
        assertThat(db.queryForObject("select retryable from team_wetask_auto_job",Boolean.class)).isFalse();
        assertThat(mockingDetails(browser).getInvocations()).hasSize(1);
    }

    @Test void desktopActionsFitAnUpgradedLegacySchemaAndCannotReplayAnUncertainPost() {
        var current=new Todo("check","B","001","项目","周报","进行中","P2",0,null,7L,
                "下载 weekly.xlsx，填写并提交表单\n项目：星云",BOTH);
        snapshot(List.of(current));
        var id=db.queryForObject("select id from team_wetask_auto_job",String.class);
        var member=members.list().getFirst();
        var tools=List.of("BROWSER_DOWNLOAD","BROWSER_SUBMIT");
        var url="https://reports.example.org/weekly";
        db.update("update team_wetask_auto_policy set tools=?,browser_url=?",
                com.finflow.studio.assistant.CrewPlan.encodeTools(com.finflow.studio.assistant.CrewPlan.TOOLS),url);
        research.plan(id,inbox.requireCurrent(ORG,"B","check",7L),new com.finflow.studio.assistant.WeTaskCrewRouter.Decision(
                member,"测试","xlsx",tools));
        db.update("update team_wetask_auto_job set state='GATHERING',planned_tools=?,member_id=?,member_version=?",
                com.finflow.studio.assistant.CrewPlan.encodeTools(tools),member.id(),member.version());
        doReturn(new WeTaskBrowserReader.Page("成功下载明细","browser:receipt"))
                .when(browser).actWithProof(eq(ORG),eq(url),
                        eq("BROWSER_DOWNLOAD"),eq(id),
                        anyString(),any());
        doThrow(new IllegalStateException()).when(browser).actWithProof(
                eq(ORG),eq(url),
                eq("BROWSER_SUBMIT"),eq(id),
                anyString(),any());
        assertThat(research.gather(id)).isFalse();
        assertThat(db.queryForObject("select browser_dispatched from team_wetask_auto_job",Boolean.class)).isFalse();
        var job=dispatcher.jobs(1,false).getFirst();
        dispatcher.process(job);
        assertThat(states()).containsExactly("MANUAL");
        assertThat(db.queryForObject("select browser_dispatched from team_wetask_auto_job",Boolean.class)).isTrue();
        assertThat(db.queryForObject("select retryable from team_wetask_auto_job",Boolean.class)).isFalse();
        assertThatThrownBy(()->automation.retry(new WeTaskAutomation.Stop(ORG,"B","check",7L,true)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(mockingDetails(browser).getInvocations()).hasSize(2);
    }
    private WeTaskAutoDispatcher.Job needsRead(String request,String source) {
        var ticket=new Todo("check","B","001","项目","复核采购费用","进行中","P2",0,null,7L,
                "请核对采购费用 23 元和 28 元的合计，交付 Excel。"+request,BOTH);
        snapshot(List.of(ticket));
        var job=dispatcher.jobs(1,false).getFirst();
        dispatcher.process(job);
        assertThat(states()).containsExactly("MANUAL");
        assertThat(db.queryForList("select * from team_wetask_material")).isEmpty();
        assertThat(db.queryForObject("select reason from team_wetask_auto_job",String.class)).contains("授权");
        automation.settings(new WeTaskAutomation.Settings(ORG,true,true,List.of(source),
                source.equals("BROWSER")?"https://reports.example.org/confirmed":"",revision()));
        var stop=new WeTaskAutomation.Stop(ORG,"B","check",7L,true);
        automation.retry(stop);
        assertThat(states()).containsExactly("ROUTING");
        assertThatThrownBy(()->automation.retry(stop)).isInstanceOf(IllegalStateException.class);
        var next=dispatcher.jobs(1,false).getFirst();
        assertThat(next.id()).isEqualTo(job.id());
        dispatcher.process(next);
        return next;
    }

    @Test void automaticDeliveryPinsTheWholeOrderedManifestBeforeStartingTheCrew() {
        var ticket=new Todo("check","B","001","项目","复核采购费用","进行中","P2",0,null,7L,
                "请核对采购费用 23 元和 28 元的合计。输出领导汇报 PPT、Excel 明细和需领导决策的问题清单。",BOTH);
        snapshot(List.of(ticket));
        var job=dispatcher.jobs(1,false).getFirst();
        dispatcher.process(job);
        assertThat(states()).containsExactly("QUEUED");
        var plan=inbox.inbox(Map.of()).items().getFirst().automation();
        assertThat(plan.format()).isEqualTo("pptx");
        assertThat(plan.formats()).containsExactly("pptx","xlsx","docx");
        assertThat(plan.sources()).isEmpty();
        db.update("update team_wetask_auto_job set state='RUNNING' where id=?",job.id());
        assertThat(research.formats(job.id())).isEqualTo(plan.formats());
        assertThat(db.queryForList("select id from team_wetask_personal_action")).isEmpty();
    }

    @Test void scopedReadRequiresConsentCurrentLeaseAndVerifiedEmployeeAndProject() {
        var job=needsRead("查《星云》WeTask 工单。","WETASK");
        assertThat(states()).containsExactly("GATHERING");
        assertThat(db.queryForObject("select output_format from team_wetask_auto_job",String.class)).isEqualTo("xlsx");
        var request=research.claim(ORG,"WETASK");
        assertThat(request).containsEntry("employeeId","001").containsEntry("projectKey","B").containsEntry("keyword","星云");
        assertThat(research.claim(ORG,"WETASK")).isEmpty();
        assertThat(research.claim(ORG,"MAIL")).isEmpty();
        String id=request.get("leaseId");
        for (var bad:List.of(new WeTaskEvidenceBridge.Receipt(id,"READY","002","B","别人的资料"),
                new WeTaskEvidenceBridge.Receipt(id,"READY","001","A","其他项目"))) {
            assertThatThrownBy(()->research.receipt(ORG,"WETASK",bad)).isInstanceOf(AccessDeniedException.class);
        }
        var receipt=new WeTaskEvidenceBridge.Receipt(id,"READY","001","B","工单已核实");
        research.receipt(ORG,"WETASK",receipt);
        research.receipt(ORG,"WETASK",new WeTaskEvidenceBridge.Receipt(id,"READY","001","B","重放"));
        assertThat(db.queryForObject("select excerpt from team_wetask_material",String.class)).isEqualTo("工单已核实");
        assertThat(research.gather(job.id())).isTrue();
        assertThatThrownBy(()->research.inputs(job.id())).isInstanceOf(AccessDeniedException.class);
        automation.stop(new WeTaskAutomation.Stop(ORG,"B","check",7L,true));
        assertThat(db.queryForList("select * from team_wetask_material")).isEmpty();
        assertThatThrownBy(()->research.receipt(ORG,"WETASK",receipt)).isInstanceOf(AccessDeniedException.class);
    }

    @Test void matchingLocalItemsAreLimitedToTheCurrentProjectAndRecheckedBeforeUse() {
        var current=new Todo("check","B","001","项目","复核采购费用","进行中","P2",0,null,7L,
                "请核对采购费用 23 元和 28 元的合计，查《星云》WeTask 工单。",BOTH);
        var related=new Todo("ref","B","001","本项目","星云已核实","进行中","P2",0,null,3L,"采购合计 51 元。",List.of());
        var other=new Todo("ref","A","001","其他项目","星云不应出现","进行中","P2",0,null,3L,"其他项目的账目",List.of());
        snapshot(List.of(current,related,other));
        dispatcher.process(dispatcher.jobs(1,false).getFirst());
        automation.settings(new WeTaskAutomation.Settings(ORG,true,true,List.of("WETASK"),"",revision()));
        automation.retry(new WeTaskAutomation.Stop(ORG,"B","check",7L,true));
        var job=dispatcher.jobs(1,false).getFirst();
        dispatcher.process(job);
        assertThat(states()).containsExactly("GATHERING");
        assertThat(research.claim(ORG,"WETASK")).isEmpty();
        assertThat(research.gather(job.id())).isTrue();
        db.update("update team_wetask_auto_job set state='RUNNING' where id=?",job.id());
        assertThat(research.inputs(job.id()).values()).singleElement().asString()
                .contains("星云已核实","51 元").doesNotContain("星云不应出现","其他项目的账目");
        db.update("delete from team_wetask_todo_item where project_key='B' and external_id='ref'");
        assertThatThrownBy(()->research.inputs(job.id())).isInstanceOf(AccessDeniedException.class);
    }

    @Test void sensitiveExcerptsCannotEnterTheRun() {
        var job=needsRead("查《星云》WeTask 工单。","WETASK");
        var request=research.claim(ORG,"WETASK");
        research.receipt(ORG,"WETASK",new WeTaskEvidenceBridge.Receipt(request.get("leaseId"),"READY","001","B","验证码：1234"));
        assertThat(db.queryForObject("select excerpt from team_wetask_material",String.class)).isEmpty();
        assertThatThrownBy(()->research.gather(job.id())).isInstanceOf(WeTaskResearch.Incomplete.class);
    }

    @Test void externalTicketCannotOverrideAuthorizedBrowserTarget() {
        needsRead("查网页 https://another.example.org/confirmed","BROWSER");
        assertThat(states()).containsExactly("MANUAL");
        assertThat(db.queryForObject("select reason from team_wetask_auto_job",String.class)).contains("授权页面不同");
        assertThat(db.queryForList("select * from team_wetask_material")).isEmpty();
    }

    private String revision() {
        return inbox.inbox(Map.of()).sources().getFirst().grantRevision();
    }

    private WeTaskAutomation.Settings tools(String revision,String... tools) {
        return new WeTaskAutomation.Settings(ORG,true,true,List.of(tools),"",revision);
    }

    @Test void onlyFreshGrantSnapshotsCanAddOrChangeToolsEvenAfterPauseAndReenable() {
        addMember();
        String initial=revision();
        assertThat(initial).matches("[0-9a-f]{64}").isEqualTo(revision());
        assertThatThrownBy(()->automation.settings(tools(null,"MAIL"))).isInstanceOf(IllegalStateException.class);
        automation.settings(tools(initial,"MAIL"));
        String granted=revision();
        assertThat(granted).isNotEqualTo(initial);
        assertThatThrownBy(()->automation.settings(tools(initial,"WETASK"))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->automation.settings(ENABLE)).isInstanceOf(IllegalStateException.class);
        automation.settings(tools(granted,"MAIL"));
        assertThat(revision()).isEqualTo(granted);
        automation.settings(new WeTaskAutomation.Settings(ORG,false,true));
        String paused=revision();
        assertThat(paused).isNotIn(initial,granted);
        assertThatThrownBy(()->automation.settings(tools(granted,"MAIL","WETASK"))).isInstanceOf(IllegalStateException.class);
        assertThat(inbox.inbox(Map.of()).sources().getFirst().automatic()).isFalse();
        automation.settings(tools(paused,"MAIL"));
        assertThat(revision()).isNotEqualTo(granted);
        assertThatThrownBy(()->automation.settings(tools(granted,"MAIL","WETASK"))).isInstanceOf(IllegalStateException.class);
        automation.settings(tools(revision()));
        assertThat(inbox.inbox(Map.of()).sources().getFirst().tools()).isEmpty();
        automation.settings(ENABLE);
    }

    @Test void evenAnInitialGrantCannotBeAppliedAfterMembershipOrLoginChange() {
        addMember();
        String initial=revision();
        db.update("update team_member set version=version+1 where tenant_id=? and username='host'",ORG);
        assertThatThrownBy(()->automation.settings(tools(initial,"MAIL"))).isInstanceOf(IllegalStateException.class);
        String renewed=revision();
        assertThat(renewed).isNotEqualTo(initial);
        db.update("update user_account set session_version=session_version+1 where username='host'");
        assertThatThrownBy(()->automation.settings(tools(renewed,"MAIL"))).isInstanceOf(IllegalStateException.class);
        assertThat(dispatcher.grants(5)).isEmpty();
    }

    @Test void requiresAPersonalMember() {
        assertThatThrownBy(()->automation.settings(ENABLE)).isInstanceOf(IllegalStateException.class);
        assertThat(dispatcher.grants(5)).isEmpty();
    }

    @Test void noEnrollmentWithoutExplicitConsent() {
        addMember();
        assertThat(dispatcher.grants(5)).isEmpty();
        assertThatThrownBy(()->automation.settings(new WeTaskAutomation.Settings(ORG,true,false)))
                .isInstanceOf(AccessDeniedException.class);
        assertThat(inbox.claim(ORG,AUTH)).isEqualTo(Map.of());
        assertThat(dispatcher.grants(5)).isEmpty();
    }

    @Test void onlyCompleteSnapshotsAreConsideredAndTheFirstPageIsNotALimit() {
        String lease=requestRead();
        var first=IntStream.range(0,100).mapToObj(n->ticket("A","read-"+n,0,List.of())).toList();
        inbox.receipt(ORG,AUTH,new WeTaskInbox.Receipt(lease,"PAGE","001",1,first));
        dispatcher.discover(new Grant(ORG,"host",guard.identity(ORG)));
        assertThat(states()).isEmpty();
        var second=List.of(ticket("A","closed",100,BOTH),ticket("A","no-submit",0,List.of("PROGRESS")),
                ticket("A","no-progress",0,List.of("SUBMIT")),ticket("A","mine",0,BOTH),
                ticket("same"),ticket("C","same",0,BOTH));
        inbox.receipt(ORG,AUTH,new WeTaskInbox.Receipt(lease,"READY","001",2,second));
        actions.stage(new WeTaskPersonalActions.Command(ORG,"A","mine",7L,"SUBMIT",null,
                "本人已处理",id(),true,null,null));
        var grant=dispatcher.grants(1).getFirst();
        dispatcher.discover(grant);
        dispatcher.discover(grant);
        assertThat(states()).containsExactly("ROUTING","ROUTING");
        assertThat(db.queryForList("select project_key from team_wetask_auto_job where external_id='same' order by project_key",
                String.class)).containsExactly("B","C");
        assertThat(dispatcher.jobs(10,true)).isEmpty();
        assertThat(dispatcher.jobs(10,false)).hasSize(2);
        assertThat(dispatcher.jobs(10,false)).isEmpty();
    }

    @Test void capTwoOutstandingTwentyPerEmployeePerDayAndNeverReassignStoppedTickets() {
        var grant=snapshot(IntStream.range(0,21).mapToObj(n->ticket("task-"+n)).toList());
        for (int n=0;n<10;n++) {
            var jobs=dispatcher.jobs(10,false);
            assertThat(jobs).hasSize(2);
            dispatcher.discover(grant);
            assertThat(states()).hasSize(2*(n+1));
            for (var job:jobs) automation.stop(new WeTaskAutomation.Stop(ORG,job.project(),job.ticket(),7L,true));
            dispatcher.discover(grant);
        }
        assertThat(states()).hasSize(20).containsOnly("STOPPED");
        db.update("update team_wetask_auto_job set created_at=current_timestamp-interval '25' hour");
        dispatcher.discover(grant);
        assertThat(states()).hasSize(21);
        assertThat(dispatcher.jobs(10,false)).hasSize(1);
    }

    @Test void expiredAndSupersededRoutingLeasesCannotCommitEvenForTheSameEmployee() {
        snapshot(List.of(ticket("one")));
        var old=dispatcher.jobs(1,false).getFirst();
        db.update("update team_wetask_auto_job set due_at=current_timestamp-interval '1' hour");
        dispatcher.process(old);
        assertThat(states()).containsExactly("ROUTING");
        var successor=dispatcher.jobs(1,false).getFirst();
        assertThat(successor.lease()).isNotEqualTo(old.lease());
        dispatcher.process(old);
        assertThat(states()).containsExactly("ROUTING");
        dispatcher.process(successor);
        assertThat(states()).containsExactly("QUEUED");
        var item=inbox.requireCurrent(ORG,"B","one",7);
        assertThat(item.automation().memberName()).isEqualTo("金额复核员");
        assertThat(item.automation().runId()).isNull();
    }

    @Test void changingMembershipDisablesTheGrantAndFencesUnfinishedWork() {
        var grant=snapshot(List.of(ticket("old")));
        var old=dispatcher.jobs(1,false).getFirst();
        db.update("update team_member set version=version+1 where tenant_id=? and username='host'",ORG);
        dispatcher.discover(grant);
        assertThat(states()).containsExactly("STOPPED");
        assertThat(db.queryForObject("select enabled from team_wetask_auto_policy",Boolean.class)).isFalse();
        dispatcher.process(old);
        assertThat(states()).containsExactly("STOPPED");
        assertThat(dispatcher.jobs(1,false)).isEmpty();
        // A delayed worker from the old identity cannot revoke a later explicit opt-in.
        automation.settings(ENABLE);
        dispatcher.discover(grant);
        assertThat(guard.enabled(ORG,"host",guard.identity(ORG))).isTrue();
    }

    @Test void employeeCanTakeOverAndAStaleRoutingResultCannotRestartTheTicket() {
        var grant=snapshot(List.of(ticket("one"),ticket("two")));
        var jobs=dispatcher.jobs(2,false);
        var first=jobs.getFirst();
        automation.stop(new WeTaskAutomation.Stop(ORG,first.project(),first.ticket(),7L,true));
        dispatcher.process(first);
        dispatcher.process(jobs.getLast());
        assertThat(states()).containsExactlyInAnyOrder("STOPPED","QUEUED");
        automation.settings(new WeTaskAutomation.Settings(ORG,false,true));
        dispatcher.discover(grant);
        assertThat(states()).containsOnly("STOPPED");
        assertThat(dispatcher.jobs(10,false)).isEmpty();
    }

    @Test void stoppingAJobWithdrawsPendingProgressButLeavesAnInFlightWriteForReconciliation() {
        snapshot(List.of(ticket("first"),ticket("second")));
        var jobs=dispatcher.jobs(2,false);
        for (var job:jobs) {
            dispatcher.process(job);
            db.update("update team_wetask_auto_job set state='RUNNING' where id=? and state='QUEUED'",job.id());
            var item=inbox.requireCurrent(ORG,job.project(),job.ticket(),job.version());
            var action=actions.progress(job.id(),job.version(),item,false);
            if ("second".equals(job.ticket()))
                db.update("update team_wetask_personal_action set state='LEASED' where id=?",action.id());
            automation.stop(new WeTaskAutomation.Stop(ORG,job.project(),job.ticket(),job.version(),true));
        }
        assertThat(states()).containsExactly("STOPPED","STOPPED");
        assertThat(db.queryForList("select state from team_wetask_personal_action order by external_id",String.class))
                .containsExactly("FAILED","LEASED");
        assertThat(db.queryForObject("select note from team_wetask_personal_action where external_id='first'",String.class))
                .isNull();
    }
}
