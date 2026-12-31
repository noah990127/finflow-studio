package com.finflow.studio.assistant;

import com.finflow.studio.assistant.AssistantCanvasController.Open;
import com.finflow.studio.assistant.AssistantCanvasController.PersonalCopy;
import com.finflow.studio.teamops.TeamOrgService;
import com.finflow.studio.assistant.AssistantCanvasController.Export;
import com.finflow.studio.assistant.AssistantCanvasController.Suggest;
import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.deliverable.DeliverableService;
import com.finflow.studio.knowledge.NativeDocumentController;
import com.finflow.studio.project.ProjectService;
import com.finflow.studio.teamops.TeamDatabaseTest;
import com.finflow.studio.worker.WorkerClient;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SpringBootTest(properties={
        "spring.datasource.url=jdbc:h2:mem:private-canvas;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.default-username=owner","finflow.auth.default-password=canvas-test-password",
        "finflow.teamops.scan-start-ms=3600000","finflow.storage.root=./target/private-canvas",
        "finflow.crew.model-base-url=http://127.0.0.1:17493/v1","finflow.worker.base-url=http://127.0.0.1:1"})
class AssistantCanvasTest extends TeamDatabaseTest {
    @Autowired AssistantCanvasController canvas;
    @Autowired CanvasReviews reviews;
    @Autowired com.finflow.studio.teamops.TeamInbox inbox;
    @Autowired com.finflow.studio.teamops.TeamOrgService org;
    @Autowired com.finflow.studio.auth.FixedAccountService accounts;
    @Autowired NativeDocumentController docs;
    @Autowired AgentCrewRuns runs;
    @Autowired AgentCrewCatalog members;
    @Autowired AssistantService assistant;
    @Autowired AgentMemoryService memory;
    @Autowired WritingPreferences writing;
    @Autowired AssistantPlanner planner;
    @Autowired ProjectService projects;
    @Autowired DeliverableService outputs;
    @Autowired JdbcTemplate db;
    @MockitoSpyBean WorkerClient worker;
    private ActorContext.Scope login;
    private String project,session,runId;
    private Open open;
    private static String key() { return UUID.randomUUID().toString(); }

    @BeforeEach void init() {
        login=ActorContext.bind("owner");
        project=projects.create("个人项目","").id();
        session=assistant.createSession(project,"总结").id();
        open=new Open(session,key(),null,null);
        runId=key();
        db.update("""
                insert into assistant_run(id,session_id,plan_id,idempotency_key,trace_id,status,created_at)
                values(?,?,?,?,?,'SUCCEEDED',current_timestamp)
                """,runId,session,key(),key(),key());
        db.update("""
                insert into assistant_message(id,session_id,role,content,trace_id,created_at)
                values(?,?,'ASSISTANT',?,?,current_timestamp)
                """,open.messageId(),session,"# 技术评审\n\n正文 17 项。",runId);
        doReturn(Map.of("baseUrl","http://127.0.0.1:17493/v1","executor","direct-api-v2","tools",List.of()))
                .when(worker).fixedWorkModel(eq("snapshot"),any(),any());
    }
    @AfterEach void close() { login.close(); }

    private String preferences(Map<String,Object> values) {
        return memory.save(new AssistantModels.MemoryRequest("USER_PREFERENCE",null,WritingPreferences.KEY,values,"")).id();
    }

    @Test void writingScopesAreExplicitPersonalRevocableAndExcludedFromOrdinaryMemory() {
        var id=preferences(Map.of("style","先列关键数据"));
        try {
            assertThat(writing.chat(session,List.of())).isEmpty();
            assertThat(writing.crew(session,Map.of())).isEmpty();
            assertThat(memory.ordinary(project)).noneMatch(m->m.id().equals(id));
            assertThatThrownBy(()->preferences(Map.of("crew","true"))).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(()->preferences(Map.of("tool","write"))).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(()->preferences(Map.of("role","长".repeat(161)))).isInstanceOf(IllegalArgumentException.class);
            preferences(Map.of("style","先列关键数据","chat",true));
            var history=List.of(Map.of("role","assistant","content","原消息"));
            var chat=writing.chat(session,history);
            assertThat(chat).hasSize(2);
            assertThat(chat.getFirst()).containsEntry("role","user");
            assertThat(chat.getFirst().get("content")).contains("先列关键数据");
            var request=planner.continuousRequest("整理报告","project-home",AssistantPlanner.WorkspaceContext.empty(),
                    session,"APPROVAL",key(),"http://127.0.0.1",key(),false,0,TacitAgentTask.OTHER);
            assertThat(request.get("goal")).isEqualTo("整理报告");
            assertThat(request.get("recent_messages")).isEqualTo(writing.chat(session,List.of()));
            assertThat(history).hasSize(1);
            assertThat(writing.crew(session,Map.of())).isEmpty();
            preferences(Map.of("role","研发主管","crew",true,"chat",true));
            assertThat(writing.crew(session,Map.of("目标","保持原文")))
                    .containsEntry("目标","保持原文").containsKey("写作偏好");
            try(var ignored=ActorContext.bind("elsewhere")) {
                assertThat(writing.chat(session,List.of())).isEmpty();
                assertThat(writing.crew(session,Map.of())).isEmpty();
                assertThatThrownBy(()->memory.delete(id)).isInstanceOf(IllegalArgumentException.class);
            }
            var team=assistant.createSession(project,"团队委派").id();
            db.update("insert into assistant_crew_task_session(owner_id,tenant_id,task_id,session_id) values(?,?,?,?)",
                    "owner",key(),key(),team);
            assertThat(writing.chat(team,List.of())).isEmpty();
            assertThat(writing.crew(team,Map.of())).isEmpty();
            preferences(Map.of("style","先列关键数据","chat",true,"crew",true,"paused",true));
            assertThat(writing.chat(session,List.of())).isEmpty();
            assertThat(writing.crew(session,Map.of())).isEmpty();
        } finally {
            memory.delete(id);
        }
        assertThat(db.queryForObject("select value_json from agent_memory where id=?",String.class,id)).isEqualTo("{}");
        assertThat(writing.chat(session,List.of())).isEmpty();
    }

    @Test void copiesAreExplicitVersionedPrivateAndNeverReplaceEditsOrCallTheModel() throws Exception {
        var tenant=org.create(new TeamOrgService.CreateTenant("交付团队",key(),true)).id();
        var text="# 周报草稿\n\n阶段交付 17 项。";
        var request=new PersonalCopy("owner",tenant,project,"REPORT_COPY",text,true);
        var result=canvas.personalCopy(request);
        assertThat(result.projectId()).isEqualTo(project);
        assertThat(result.origin()).isEqualTo("REPORT_COPY");
        assertThat(result.name()).contains("个人副本","周报草稿");
        var id=result.resourceId();
        assertThat(docs.read("deliverables",id).content()).isEqualTo(text);
        assertThat(canvas.evidence(id).sources()).isEmpty();
        docs.save("deliverables",id,new NativeDocumentController.Save("我的修改",1));
        assertThat(canvas.personalCopy(request).resourceId()).isEqualTo(id);
        assertThat(docs.read("deliverables",id).content()).isEqualTo("我的修改");
        assertThat(docs.readVersion("deliverables",id,1).content()).isEqualTo(text);
        var fresh=canvas.personalCopy(new PersonalCopy("owner",tenant,project,"REPORT_COPY",text+"更新",true));
        assertThat(fresh.resourceId()).isNotEqualTo(id);
        assertThat(db.queryForObject("select count(*) from assistant_canvas_review where resource_id=?",Integer.class,id)).isZero();
        verify(worker,never()).fixedWorkModel(eq("execute"),any(),any());
        assertThat(request.toString()).doesNotContain(text);
        assertThatThrownBy(()->canvas.personalCopy(new PersonalCopy("owner",tenant,project,"CREW",text,true)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->canvas.personalCopy(new PersonalCopy("owner",tenant,project,"ANSWER_COPY"," ",true)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->canvas.personalCopy(new PersonalCopy("owner",tenant,project,"ANSWER_COPY",text,"true")))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->canvas.personalCopy(new PersonalCopy("other",tenant,project,"ANSWER_COPY",text,true)))
                .isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->canvas.personalCopy(new PersonalCopy("owner",key(),project,"ANSWER_COPY",text,true)))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test void firstTeamDraftCreatesOnePrivateSpaceAndRejectsStaleLoginsAndRevokedMemberships() {
        var user=accounts.accept(accounts.invite("u"+key(),false).token(),key());
        var tenant=org.create(new TeamOrgService.CreateTenant("协作",key(),true)).id();
        org.member(tenant,new TeamOrgService.EditMember(user,"成员","MEMBER","","",List.of(),"",
                true,List.of(),0,key(),true));
        var copy=new PersonalCopy(user,tenant,"","ANSWER_COPY","# 回答\n\n逐条核对",true);
        String id;
        try(var ignored=ActorContext.bind(user)) {
            assertThatThrownBy(()->canvas.personalCopy(new PersonalCopy(user,tenant,project,"ANSWER_COPY","正文",true)))
                    .isInstanceOf(AccessDeniedException.class);
            var namesake = projects.create("个人空间", "手动项目");
            var result=canvas.personalCopy(copy);
            id=result.resourceId();
            assertThat(result.projectId()).isNotEqualTo(namesake.id());
            assertThat(projects.ensurePersonalSpace().id()).isEqualTo(result.projectId());
            assertThat(canvas.personalCopy(copy).resourceId()).isEqualTo(id);
            assertThat(projects.list()).extracting(com.finflow.studio.project.Project::id)
                    .containsExactlyInAnyOrder(result.projectId(), namesake.id());
            db.update("update team_member set enabled=false where tenant_id=? and username=?",tenant,user);
            assertThatThrownBy(()->canvas.personalCopy(copy)).isInstanceOf(AccessDeniedException.class);
        }
        assertThatThrownBy(()->canvas.evidence(id)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->canvas.personalCopy(copy)).isInstanceOf(AccessDeniedException.class);
    }

    @Test void exportUsesOnlyTheSavedVersionWithoutPublishingOrInvokingAModel() throws Exception {
        var id=canvas.open(open).resourceId();
        docs.save("deliverables",id,new NativeDocumentController.Save("第二版机密",1));
        for(var invalid:List.of(new Export(1,"docx","true"),new Export(0,"docx",true),
                new Export(3,"pdf",true),new Export(1,"html",true))) {
            assertThatThrownBy(()->canvas.export(id,invalid)).isInstanceOf(IllegalArgumentException.class);
        }
        try(var ignored=ActorContext.bind("elsewhere")) {
            assertThatThrownBy(()->canvas.export(id,new Export(1,"pdf",true))).isInstanceOf(AccessDeniedException.class);
        }
        verify(worker,never()).generateDeliverableArtifact(any(),any());
        doAnswer(call->{
            Map<?,?> payload=call.getArgument(1);
            assertThat(payload.get("plan_mode")).isEqualTo("fixed");
            assertThat(payload.get("sections").toString()).contains("技术评审","正文 17 项").doesNotContain("第二版机密");
            return new WorkerClient.DeliverableArtifact(new byte[]{1,2,3},Map.of());
        }).when(worker).generateDeliverableArtifact(eq("docx"),any());
        var result=canvas.export(id,new Export(1,"docx",true));
        assertThat(result.getHeaders().getContentDisposition().getFilename()).isEqualTo("canvas-v1.docx");
        assertThat(result.getBody()).containsExactly(1,2,3);
        assertThat(outputs.list(project)).hasSize(1);
        assertThat(docs.read("deliverables",id).content()).isEqualTo("第二版机密");
        verify(worker,never()).fixedWorkModel(any(),any(),any());
    }

    private void addEvidence(String file,int version,String content) {
        var vid=key();
        db.update("""
            insert into file_version(id,resource_id,version_number,original_name,media_type,storage_path,size_bytes,checksum,
                parse_status,created_at) values(?,?,?,?,'text/plain','unused',?,?,'READY',current_timestamp)
            """,vid,file,version,"证据-"+version+".txt",content.length(),key());
        db.update("""
            insert into knowledge_ref(id,project_id,resource_id,file_version_id,version_number,chunk_index,source_name,
                text_content,location_json,content_hash,created_at) values(?,?,?,?,?,0,'资料',?,'{}',?,current_timestamp)
            """,key(),project,file,vid,version,content,key());
    }

    @Test void historicalEvidenceMustBePinnedAndKeywordSearchNeverSilentlyTruncatesOrSwitchesVersion() {
        var id=canvas.open(open).resourceId();
        var file=key();
        db.update("""
            insert into file_resource(id,project_id,name,media_type,status,current_version,created_at,updated_at)
                values(?,?,'新版.txt','text/plain','READY',3,current_timestamp,current_timestamp)
            """,file,project);
        addEvidence(file,1,"开头内容"+"甲".repeat(14000)+"回款 17 元");
        addEvidence(file,2,"未授权的历史版本");
        addEvidence(file,3,"别的版本");
        var first=new CrewArtifacts.Source(file,1);
        var command=new Suggest(1,"CHECK","正文",first,true,"回款");
        assertThatThrownBy(()->canvas.suggest(id,command)).isInstanceOf(IllegalStateException.class);
        db.update("update assistant_canvas set sources_json=? where resource_id=?",
                "[{\"id\":\""+file+"\",\"version\":1}]",id);
        assertThat(canvas.evidence(id).available()).extracting(CrewArtifacts.Choice::version).containsExactly(3,1);
        assertThatThrownBy(()->canvas.suggest(id,new Suggest(1,"CHECK","正文",new CrewArtifacts.Source(file,2),true)))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->canvas.suggest(id,new Suggest(1,"CHECK","正文",first,true)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("定位词");
        assertThatThrownBy(()->canvas.suggest(id,new Suggest(1,"CHECK","正文",first,true,"不存在")))
                .isInstanceOf(IllegalArgumentException.class);
        verify(worker,never()).fixedWorkModel(any(),any(),any());
        doReturn(Map.of("content","检查完毕")).when(worker).fixedWorkModel(eq("execute"),any(),any());
        assertThat(canvas.suggest(id,command).evidence()).contains("证据-1.txt","回款 17 元","首个匹配")
                .doesNotContain("开头内容","别的版本");
        doAnswer(call->{
            db.update("update knowledge_ref set text_content='回款 99 元' where resource_id=? and version_number=1",file);
            return Map.of("content","过期核对");
        }).when(worker).fixedWorkModel(eq("execute"),any(),any());
        assertThatThrownBy(()->canvas.suggest(id,command)).isInstanceOf(IllegalStateException.class);
    }

    @Test void concurrentOpenSurvivesReloadAndRecoveryAddsANewVersion() throws Exception {
        var gate=new CyclicBarrier(2);
        try(var pool=Executors.newFixedThreadPool(2)) {
            var first=pool.submit(()->{
                try(var ignored=ActorContext.bind("owner")){
                    gate.await(10,TimeUnit.SECONDS);
                    return canvas.open(new Open(session,null,runId,null));
                }
            });
            gate.await(10,TimeUnit.SECONDS);
            var second=canvas.open(open);
            assertThat(first.get(10,TimeUnit.SECONDS)).isEqualTo(second);
            assertThat(outputs.list(project)).hasSize(1);
            var id=second.resourceId();
            var v1=docs.read("deliverables",id);
            assertThat(v1.content()).isEqualTo("# 技术评审\n\n正文 17 项。");
            assertThat(docs.save("deliverables",id,new NativeDocumentController.Save("二稿",1)).version()).isEqualTo(2);
            assertThatThrownBy(()->docs.save("deliverables",id,new NativeDocumentController.Save("过期",1)))
                    .isInstanceOf(IllegalStateException.class);
            var original=docs.readVersion("deliverables",id,1);
            assertThat(docs.save("deliverables",id,new NativeDocumentController.Save(original.content(),2)).version()).isEqualTo(3);
            assertThat(docs.readVersion("deliverables",id,2).content()).isEqualTo("二稿");
            assertThat(canvas.open(open)).isEqualTo(second);
        }
    }

    @Test void rejectForeignPrivateInputsAndRequireLiteralConsent(){
        var id=canvas.open(open).resourceId();
        try(var ignored=ActorContext.bind("elsewhere")) {
            assertThatThrownBy(()->canvas.open(open)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->canvas.evidence(id)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->canvas.suggest(id,new Suggest(1,"CHECK","正文",null,true)))
                    .isInstanceOf(AccessDeniedException.class);
        }
        for(Object invalid:List.of(false,"true",1)) {
            assertThatThrownBy(()->canvas.suggest(id,new Suggest(1,"CHECK","正文",null,invalid)))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(()->canvas.suggest(id,new Suggest(1,"CHECK","正文",new CrewArtifacts.Source(key(),1),true)))
                .isInstanceOf(IllegalStateException.class);
        db.update("update assistant_message set role='USER' where id=?",open.messageId());
        assertThatThrownBy(()->canvas.open(open)).isInstanceOf(AccessDeniedException.class);
        db.update("update project set deleted=true where id=?",project);
        assertThatThrownBy(()->canvas.evidence(id)).isInstanceOf(AccessDeniedException.class);
        verify(worker,never()).fixedWorkModel(eq("execute"),any(),any());
    }

    @Test void readOnlyInferenceRejectsScopeChangeAndUnapprovedSnapshot() throws Exception {
        var id=canvas.open(open).resourceId();
        doAnswer(call->{
            Map<?,?> body=call.getArgument(1);
            assertThat(body.get("inputs")).isEqualTo(Map.of("选区","正文"));
            return Map.of("content","正式正文");
        }).when(worker).fixedWorkModel(eq("execute"),any(),any());
        var command=new Suggest(1,"POLISH","正文",null,true);
        assertThat(canvas.suggest(id,command).text()).isEqualTo("正式正文");
        assertThat(docs.read("deliverables",id).version()).isEqualTo(1);
        doAnswer(call->{
            docs.save("deliverables",id,new NativeDocumentController.Save("另一窗口",1));
            return Map.of("content","过期建议");
        }).when(worker).fixedWorkModel(eq("execute"),any(),any());
        assertThatThrownBy(()->canvas.suggest(id,command)).isInstanceOf(IllegalStateException.class);
        doReturn(Map.of("baseUrl","https://not-selected.invalid","tools",List.of("write")))
                .when(worker).fixedWorkModel(eq("snapshot"),any(),any());
        assertThatThrownBy(()->canvas.suggest(id,new Suggest(2,"EXPAND","另一窗口",null,true)))
                .isInstanceOf(IllegalStateException.class);
        verify(worker,times(2)).fixedWorkModel(eq("execute"),any(),any());
    }

    @Test void reviewCopiesOnlyTheConfirmedSnapshotAndRequiresBothLiveMemberships() throws Exception {
        String resource=canvas.open(open).resourceId();
        String body=docs.read("deliverables",resource).content();
        String user=accounts.accept(accounts.invite("u"+key(),false).token(),key());
        String tenant=org.create(new com.finflow.studio.teamops.TeamOrgService.CreateTenant("协作",key(),true)).id();
        org.member(tenant,new com.finflow.studio.teamops.TeamOrgService.EditMember(user,"某同事","MEMBER","",
                "",List.of(),"",true,List.of(),0,key(),true));
        String p=org.project(tenant,new com.finflow.studio.teamops.TeamOrgService.EditProject(null,"测试项目","",
                "owner","","ACTIVE",List.of(user),null,null,List.of(),0,0,key(),true)).id();
        String k=key();
        var input=new CanvasReviews.Request(k,1,body.indexOf("正文"),"正文","核对",tenant,p,user,null,true);
        assertThat(reviews.projects(tenant)).extracting(CanvasReviews.Project::id).containsExactly(p);
        assertThat(reviews.reviewers(tenant,p)).extracting(CanvasReviews.Reviewer::username).containsExactly(user);
        String before;
        try(var ignored=ActorContext.bind(user)) {
            assertThatThrownBy(()->reviews.share(resource,input)).isInstanceOf(AccessDeniedException.class);
            before=inbox.read("ALL",1,15,1,true,true,"").orElseThrow().revision();
        }
        assertThatThrownBy(()->reviews.share(resource,new CanvasReviews.Request(k,1,0,"正文","核对",
                tenant,p,user,null,true))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->reviews.share(resource,new CanvasReviews.Request(k,1,0,"#","核对",
                tenant,p,user,null,"true"))).isInstanceOf(IllegalArgumentException.class);
        reviews.share(resource,input);
        reviews.share(resource,input);
        assertThat(reviews.history(resource,1).items()).hasSize(1);
        assertThatThrownBy(()->reviews.decide(k,new CanvasReviews.Decision("REPLY","伪造",true)))
                .isInstanceOf(AccessDeniedException.class);
        docs.save("deliverables",resource,new NativeDocumentController.Save("新内容",1));
        assertThatThrownBy(()->reviews.share(resource,input)).isInstanceOf(IllegalStateException.class);
        try(var ignored=ActorContext.bind(user)) {
            assertThat(inbox.read("ALL",1,15,1,true,true,before).orElseThrow().canvasReviews()).isOne();
            assertThat(reviews.inbox(1).items()).hasSize(1);
            assertThat(reviews.detail(k).text()).isEqualTo("正文");
            assertThatThrownBy(()->reviews.history(resource,1)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->reviews.decide(k,new CanvasReviews.Decision("WITHDRAW",null,true)))
                    .isInstanceOf(AccessDeniedException.class);
            reviews.decide(k,new CanvasReviews.Decision("REPLY","确认",true));
            reviews.decide(k,new CanvasReviews.Decision("REPLY","确认",true));
            assertThatThrownBy(()->reviews.decide(k,new CanvasReviews.Decision("REPLY","换意见",true)))
                    .isInstanceOf(AccessDeniedException.class);
            assertThat(reviews.inbox(1).items()).isEmpty();
            assertThatThrownBy(()->reviews.detail(k)).isInstanceOf(AccessDeniedException.class);
        }
        assertThat(inbox.list("ALL",1,10).canvasReviews()).isOne();
        assertThat(reviews.detail(k).answer()).isEqualTo("确认");
        reviews.decide(k,new CanvasReviews.Decision("CLOSE",null,true));
        assertThat(inbox.list("ALL",1,10).canvasReviews()).isZero();
        String second=key();
        reviews.share(resource,new CanvasReviews.Request(second,2,0,"新内容","再核对",tenant,p,user,null,true));
        org.project(tenant,new com.finflow.studio.teamops.TeamOrgService.EditProject(p,"测试项目","",
                "owner","","ACTIVE",List.of(),null,null,List.of(),0,1,key(),true));
        try(var ignored=ActorContext.bind(user)) {
            assertThat(reviews.projects(tenant)).isEmpty();
            assertThat(inbox.list("ALL",1,10).canvasReviews()).isZero();
            assertThatThrownBy(()->reviews.detail(second)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->reviews.decide(second,new CanvasReviews.Decision("REPLY","不应交付",true)))
                    .isInstanceOf(AccessDeniedException.class);
        }
        reviews.decide(second,new CanvasReviews.Decision("WITHDRAW",null,true));
        assertThatThrownBy(()->reviews.detail(second)).isInstanceOf(AccessDeniedException.class);
        verify(worker,never()).fixedWorkModelStreaming(any(),any());
    }

    @Test void privateMemberReviewIsReplaySafeAndToolFree() throws Exception {
        String id=canvas.open(open).resourceId(), name="审核"+key().substring(0,6);
        var crew=members.save(new AgentCrewCatalog.Crew(null,name,0,List.of(
                new AgentCrewCatalog.Role(name,"只核对选区"))));
        var member=new AgentCrewRunController.Member(crew.id(),crew.version());
        var q=new CanvasReviews.Request(key(),1,2,"技术评审","核对标题",null,null,null,member,true);
        doReturn(Map.of("content","措辞明确")).when(worker).fixedWorkModelStreaming(any(),any());
        var receipt=reviews.ai(id,q);
        assertThat(reviews.ai(id,q)).isEqualTo(receipt);
        await().atMost(Duration.ofSeconds(20)).until(()->{
            try(var ignored=ActorContext.bind("owner")) {
                return "措辞明确".equals(reviews.detail(receipt.id()).answer());
            }
        });
        assertThat(reviews.history(id,1).items()).hasSize(1);
        var run=runs.get(session,runs.recent(session).getFirst().id());
        assertThat(run.input()).contains("技术评审").doesNotContain("正文");
        assertThat(run.work()).isNull();
        assertThat(inbox.list("ALL",1,10).canvasReviews()).isZero();
        try(var ignored=ActorContext.bind("another")) {
            assertThatThrownBy(()->reviews.detail(receipt.id())).isInstanceOf(AccessDeniedException.class);
        }
    }

    @Test void crewUsesOnlyFinalTextAndPreservesItsOriginal() throws Exception {
        var selected=List.of("初审","汇报").stream().map(role->{
            var name=role+key().substring(0,6);
            var crew=members.save(new AgentCrewCatalog.Crew(null,name,0,
                    List.of(new AgentCrewCatalog.Role(name,"只依据输入给出核对结果"))));
            return new AgentCrewRunController.Member(crew.id(),crew.version());
        }).toList();
        var start=new AgentCrewRunController.Start(selected,"核对一项",key());
        doReturn(Map.of("content","首轮审查"),Map.of("content","最终文本")).when(worker).fixedWorkModelStreaming(any(),any());
        String run=runs.submit(session,start.requestId(),start,null).id();
        await().atMost(Duration.ofSeconds(20)).until(()->{
            try(var ignored=ActorContext.bind("owner")) { return runs.get(session,run).status().equals("SUCCEEDED"); }
        });
        var result=canvas.open(new Open(session,null,null,run));
        var doc=docs.read("deliverables",result.resourceId());
        assertThat(doc.content()).isEqualTo("最终文本");
        docs.save("deliverables",doc.id(),new NativeDocumentController.Save("修改后",1));
        assertThat(runs.get(session,run).outputs()).containsExactly("首轮审查","最终文本");
    }
}
