package com.finflow.studio.office;

import com.auth0.jwt.JWT;
import com.auth0.jwt.algorithms.Algorithm;
import com.finflow.studio.auth.*;
import com.finflow.studio.deliverable.DeliverableService;
import com.finflow.studio.knowledge.KnowledgeService;
import com.finflow.studio.office.OfficeModels.CallbackRequest;
import com.finflow.studio.office.OfficeModels.SessionResponse;
import com.finflow.studio.project.ProjectService;
import com.finflow.studio.teamops.TeamDatabaseTest;
import com.finflow.studio.teamops.TeamOrgService;
import com.sun.net.httpserver.HttpServer;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.*;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties={
    "spring.datasource.url=jdbc:h2:mem:office-live;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
    "finflow.auth.default-username=owner","finflow.auth.default-password=office-test-password",
    "finflow.storage.root=./target/office-live","finflow.office.enabled=true",
    "finflow.teamops.scan-start-ms=3600000","finflow.worker.base-url=http://127.0.0.1:1"})
class OfficeCollaborationTest extends TeamDatabaseTest {
    static final String secret=UUID.randomUUID().toString();
    static final Map<String,byte[]> packages=new ConcurrentHashMap<>();
    static HttpServer server;
    static String base;
    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry r) throws IOException {
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        base="http://127.0.0.1:"+server.getAddress().getPort();
        server.createContext("/cache/files/",exchange->{
            var bytes=packages.get(exchange.getRequestURI().getPath());
            exchange.sendResponseHeaders(bytes==null?404:200,bytes==null?-1:bytes.length);
            if(bytes!=null) exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.createContext("/coauthoring/CommandService.ashx",e->{
            e.getResponseHeaders().add("Content-Type","application/json");
            e.sendResponseHeaders(200,0);
            e.getResponseBody().write("{\"error\":0}".getBytes());
            e.close();
        });
        server.start();
        r.add("finflow.office.internal-document-server-url",()->base);
        r.add("finflow.office.document-server-url",()->"/office");
        r.add("finflow.office.jwt-secret",()->secret);
    }
    @AfterAll static void shutdown(){server.stop(0);}
    @Autowired JdbcTemplate db;
    @Autowired OfficeCollaboration rooms;
    @Autowired OfficeSessionService solo;
    @Autowired KnowledgeService files;
    @Autowired com.finflow.studio.knowledge.KnowledgeController fileController;
    @Autowired ProjectService projects;
    @Autowired TeamOrgService org;
    @Autowired DeliverableService outputs;
    @Autowired FixedAccountService accounts;
    String colleague,tenant,project,privateId;
    ActorContext.Scope scope;
    static String key(){return UUID.randomUUID().toString();}
    @BeforeEach void setup(){
        scope=ActorContext.bind("owner");
        privateId=projects.create("只给自己","").id();
        colleague=accounts.accept(accounts.invite("u"+key(),false).token(),key());
        tenant=org.create(new TeamOrgService.CreateTenant("协作",key(),true)).id();
        org.member(tenant,new TeamOrgService.EditMember(colleague,"同时编辑的同事","MEMBER","",
                "",List.of(),"",true,List.of(),0,key(),true));
        project=org.project(tenant,new TeamOrgService.EditProject(null,"协作项目","",
                "owner","","ACTIVE",List.of(colleague),null,null,List.of(),0,0,key(),true)).id();
    }
    @AfterEach void after(){scope.close();}
    private static byte[] document(String type,String value) throws IOException {
        var b=new ByteArrayOutputStream();
        switch(type) {
            case "docx" -> {try(var d=new XWPFDocument()){d.createParagraph().createRun().setText(value);d.write(b);}}
            case "xlsx" -> {try(var x=new XSSFWorkbook()){x.createSheet().createRow(0).createCell(0).setCellValue(value);x.write(b);}}
            case "pptx" -> {try(var p=new XMLSlideShow()){p.createSlide().createTextBox().setText(value);p.write(b);}}
            default -> throw new IllegalArgumentException();
        }
        return b.toByteArray();
    }
    private static String field(SessionResponse session,String part,String field){
        return (String)((Map<?,?>)session.config().get(part)).get(field);
    }
    private static String callback(SessionResponse session){
        return field(session,"editorConfig","callbackUrl").split("ticket=")[1];
    }
    private static String content(SessionResponse session){
        return field(session,"document","url").split("ticket=")[1];
    }
    private static CallbackRequest save(SessionResponse session,int status,byte[] bytes,String stamp) {
        String key=field(session,"document","key"),url=base+"/cache/files/"+key();
        packages.put(url.substring(base.length()),bytes);
        var body=Map.<String,Object>of("status",status,"url",url,"key",key,"lastsave",stamp);
        String token=JWT.create().withClaim("payload",body).sign(Algorithm.HMAC256(secret));
        return new CallbackRequest(status,url,key,token);
    }
    private OfficeCollaboration.Invite invite(String kind,String id){
        return new OfficeCollaboration.Invite(kind,id,1,tenant,project,List.of(colleague),true);
    }
    private String original() throws IOException {
        return files.importBytes(privateId,"合同.docx","application/octet-stream",document("docx","原件")).id();
    }

    @ParameterizedTest @ValueSource(strings={"docx","xlsx","pptx"})
    void fastCoeditingRetainsKeyAcrossForceSavesAndRotatesOnceOnFinal(String type) throws Exception {
        byte[] initial=document(type,"原稿");
        boolean file=type.equals("docx");
        String id=file?files.importBytes(privateId,"合同.docx","application/octet-stream",initial).id()
                :outputs.importArtifact(privateId,null,"交付",type,null,new MockMultipartFile("file","交付."+type,
                        "application/octet-stream",initial)).id();
        var q=invite(file?"files":"deliverables",id);
        var room=rooms.open(q);
        assertThat(rooms.open(q).id()).isEqualTo(room.id());
        String rid=room.id();
        var first=rooms.join(rid);
        assertThat(room.members()).hasSize(2);
        SessionResponse second;
        try(var ignored=ActorContext.bind(colleague)){
            second=rooms.join(rid);
            assertThat(rooms.list().rooms()).extracting(OfficeCollaboration.Room::id).contains(rid);
            assertThat(new NamedParameterJdbcTemplate(db).query(OfficeCollaboration.desktopCandidates(),
                    Map.of("actor",colleague,"tenant",tenant),(r,i)->r.getString("source_id"))).containsExactly(rid);
            assertThatThrownBy(()->rooms.close(rid,new OfficeCollaboration.Close(true))).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->projects.get(privateId)).isInstanceOf(RuntimeException.class);
        }
        assertThat(field(first,"document","key")).isEqualTo(field(second,"document","key"));
        assertThat(JWT.decode(second.config().get("token").toString()).getSubject()).isEqualTo(colleague);
        assertThatThrownBy(()->rooms.forceSave(rid,new OfficeCollaboration.Save(0))).isInstanceOf(IllegalStateException.class);
        assertThat(rooms.forceSave(rid,new OfficeCollaboration.Save(1))).containsEntry("status","QUEUED");
        assertThat(rooms.room(rid).version()).isEqualTo(1);
        var data=new MockHttpServletResponse();
        rooms.content(rid,content(second),data);
        assertThat(data.getContentAsByteArray()).isEqualTo(initial);
        var one=save(first,6,document(type,"初步"),"2026-01-02T00:00:00Z");
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()){
            var futures=java.util.stream.IntStream.range(0,4).mapToObj(i->pool.submit(()->
                    rooms.receive(rid,callback(first),one,null))).toList();
            for(var future:futures)assertThat(future.get(30,TimeUnit.SECONDS)).containsEntry("error",0);
        }
        assertThat(rooms.room(rid).version()).isEqualTo(2);
        assertThat(field(rooms.join(rid),"document","key")).isEqualTo(one.key());
        var finalBytes=document(type,"合并成果");
        var two=save(second,6,finalBytes,"2026-01-03T00:00:00Z");
        assertThat(rooms.receive(rid,callback(second),two,null)).containsEntry("error",0);
        var late=save(first,6,initial,"2026-01-01T00:00:00Z");
        assertThat(rooms.receive(rid,callback(first),late,null)).containsEntry("error",0);
        var finish=save(second,2,finalBytes,"2026-01-03T00:00:00Z");
        assertThat(rooms.receive(rid,callback(second),finish,null)).containsEntry("error",0);
        assertThat(rooms.receive(rid,callback(second),finish,null)).containsEntry("error",0);
        assertThat(rooms.room(rid).version()).isEqualTo(3);
        assertThat(field(rooms.join(rid),"document","key")).isNotEqualTo(one.key());
        assertThat(Files.readAllBytes(file?files.filePath(id,3):outputs.path(id,3))).isEqualTo(finalBytes);
        assertThat(Files.readAllBytes(file?files.filePath(id,1):outputs.path(id,1))).isEqualTo(initial);
        assertThatThrownBy(()->rooms.content(rid,content(first),data)).isInstanceOf(AccessDeniedException.class);
        rooms.close(rid,new OfficeCollaboration.Close(true));
        assertThatThrownBy(()->rooms.join(rid)).isInstanceOf(AccessDeniedException.class);
    }

    @Test void unavailableWorkerShowsPrivateRetryPageAndStillEnforcesOwnership() throws Exception {
        var id=original();
        var response=new MockHttpServletResponse();
        fileController.renderedPreview(id,1,response);
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getContentAsString()).contains("暂时无法预览").doesNotContain("127.0.0.1",id);
        assertThat(response.getHeader("Cache-Control")).contains("no-store");
        try (var ignored=ActorContext.bind(colleague)) {
            assertThatThrownBy(()->fileController.renderedPreview(id,1,new MockHttpServletResponse()))
                .isInstanceOfAny(AccessDeniedException.class,IllegalArgumentException.class);
        }
    }

    @Test void invitationAndCallbacksRecheckMembershipAndOwnership() throws Exception {
        var id=original();
        assertThat(rooms.people(tenant,project,"同事")).extracting(OfficeCollaboration.Person::username).containsExactly(colleague);
        assertThatThrownBy(()->rooms.open(new OfficeCollaboration.Invite("files",id,1,tenant,project,
                List.of(colleague),"true"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->rooms.open(new OfficeCollaboration.Invite("files",id,1,tenant,project,
                List.of("someone"),true))).isInstanceOf(AccessDeniedException.class);
        var rid=rooms.open(invite("files",id)).id();
        assertThatThrownBy(()->solo.createFileSession(id)).isInstanceOf(IllegalStateException.class);
        assertThat(solo.createFileSession(id,"view",1).enabled()).isTrue();
        var session=rooms.join(rid);
        var req=save(session,6,document("docx","共同修改"),"");
        assertThatThrownBy(()->rooms.receive(rid,content(session),req,null)).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->rooms.receive(rid,callback(session),new CallbackRequest(2,req.url(),req.key(),req.token()),null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->rooms.receive(rid,callback(session),new CallbackRequest(6,req.url(),req.key(),
                session.config().get("token").toString()),null)).isInstanceOf(IllegalArgumentException.class);
        db.update("update team_member set enabled=false where tenant_id=? and username=?",tenant,colleague);
        assertThatThrownBy(()->rooms.content(rid,content(session),new MockHttpServletResponse())).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->rooms.receive(rid,callback(session),req,null)).isInstanceOf(AccessDeniedException.class);
        rooms.expire();
        assertThat(files.get(id).currentVersion()).isEqualTo(1);
        assertThat(solo.createFileSession(id).enabled()).isTrue();
    }

    @Test void differentWriterBadPackageAndExpiredGrantNeverOverwriteOriginal() throws Exception {
        var id=original();
        var rid=rooms.open(invite("files",id)).id();
        var s=rooms.join(rid);
        var bad=save(s,6,"error".getBytes(),"");
        assertThat(rooms.receive(rid,callback(s),bad,null)).containsEntry("error",1);
        assertThat(rooms.room(rid).state()).isEqualTo("ERROR");
        assertThatThrownBy(()->rooms.join(rid)).isInstanceOf(IllegalStateException.class);
        byte[] normal=document("docx","仅缺尾部目录");
        var partial=save(s,6,java.util.Arrays.copyOf(normal,normal.length-22),"");
        assertThat(rooms.receive(rid,callback(s),partial,null)).containsEntry("error",1);
        assertThat(files.get(id).currentVersion()).isEqualTo(1);
        byte[] external=document("docx","外部新版本");
        files.createGeneratedVersion(privateId,id,"合同.docx","application/octet-stream",external);
        var change=save(s,2,document("docx","迟到的旧改动"),"");
        assertThat(rooms.receive(rid,callback(s),change,null)).containsEntry("error",1);
        assertThat(rooms.room(rid).state()).isEqualTo("CONFLICT");
        assertThat(Files.readAllBytes(files.filePath(id,2))).isEqualTo(external);
        db.update("update office_live set expires_at=current_timestamp-interval '1' second where id=?",rid);
        assertThatThrownBy(()->rooms.join(rid)).isInstanceOf(AccessDeniedException.class);
        rooms.expire();
        assertThat(db.queryForObject("select state from office_live where id=?",String.class,rid)).isEqualTo("CLOSED");
    }
}
