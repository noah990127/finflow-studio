package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.auth.AuthController;
import com.finflow.studio.auth.FixedAccountService;
import com.finflow.studio.auth.SessionTokenService;
import com.finflow.studio.deliverable.DeliverableModels;
import com.finflow.studio.deliverable.DeliverableService;
import com.finflow.studio.project.ProjectService;
import jakarta.servlet.http.Cookie;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static com.finflow.studio.teamops.TaskModels.*;
import static com.finflow.studio.teamops.TeamOrgService.*;
import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:team-evidence;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true", "finflow.auth.default-username=default", "finflow.storage.provider=local",
        "finflow.storage.root=./target/team-evidence", "finflow.teamops.scan-start-ms=3600000"
})
@AutoConfigureMockMvc
class TeamEvidenceTest extends TeamDatabaseTest {
    @Autowired MockMvc mvc;
    @Autowired SessionTokenService tokens;
    @Autowired FixedAccountService accounts;
    @Autowired TeamOrgService org;
    @Autowired TaskService tasks;
    @Autowired TeamEvidence evidence;
    @Autowired ProjectService projects;
    @Autowired DeliverableService deliverables;
    @Autowired JdbcTemplate db;
    @Autowired JsonMapper json;

    private String tenant, employee, colleague, project;
    private Task task;
    private DeliverableModels.Response file;
    private static final byte[] CSV = "地区,合计\n华东,42\n".getBytes(StandardCharsets.UTF_8);
    private static String key() { return UUID.randomUUID().toString(); }
    private String account() {
        var username = accounts.accept(accounts.invite("u"+key(),false).token(),key());
        org.member(tenant,new EditMember(username,username,"MEMBER","","",List.of(),"",true,List.of(),0,key(),true));
        return username;
    }

    @BeforeEach void setup() {
        try (var ignored = ActorContext.bind("default")) {
            tenant = org.create(new CreateTenant("交付组",key(),true)).id();
            employee = account();
            colleague = account();
            task = tasks.create(tenant,new Input("提交报告","","","",null,List.of(),employee,
                    "default",List.of(),"P2",Instant.now().plusSeconds(86400),"含核对记录",null,null,key(),true)).task();
        }
        try (var ignored = ActorContext.bind(employee)) {
            task = tasks.act(tenant,task.id,command("CLAIM",null)).task();
            project = projects.create("私人空间","").id();
            file = csv("季度报告",CSV,"{}");
        }
    }

    private DeliverableModels.Response csv(String title, byte[] data, String spec) {
        return deliverables.importArtifact(project,null,title,"csv",spec,
                new MockMultipartFile("file","test.csv","text/csv",data));
    }

    private OutputSelection select(DeliverableModels.Response value) {
        return new OutputSelection(value.projectId(),value.id(),value.currentVersion(),value.checksum(),true);
    }

    private Command command(String action, OutputSelection selection) {
        return new Command(action,task.version,key(),true,"",60,"复核记录","",null,"","",null,"",null,null,null,selection);
    }

    @Test void authenticatedCopyUsesOneExactVersionAndSurvivesEditsAndDeletion() throws Exception {
        String path = "/api/teamops/"+tenant+"/tasks/"+task.id;
        var command = command("SUBMIT", select(file));
        var worker = new Cookie(AuthController.COOKIE_NAME,tokens.issue(employee));
        var reviewer = new Cookie(AuthController.COOKIE_NAME,tokens.issue("default"));
        mvc.perform(get(path+"/outputs").param("projectId",project).param("q","季度").cookie(worker))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[0].checksum").value(file.checksum()));
        var result = mvc.perform(post(path+"/actions").cookie(worker).contentType("application/json")
                        .content(json.writeValueAsBytes(command)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.task.status").value("SUBMITTED"))
                .andExpect(jsonPath("$.history[0].attachment.version").value(1))
                .andExpect(jsonPath("$.history[0].attachment.name").value("季度报告.csv"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result).doesNotContain(file.id(),project,"私人空间","storage_path","source_spec_json");
        long version = task.version+1;
        try (var ignored = ActorContext.bind(employee)) {
            deliverables.createEditedVersion(file.id(),1,"region,number\nOther,0".getBytes(StandardCharsets.UTF_8));
            assertThat(evidence.download(tenant,task.id,version).bytes()).isEqualTo(CSV);
            deliverables.delete(file.id());
            projects.delete(project);
            var replay = tasks.act(tenant,task.id,command);
            assertThat(replay.task().version).isEqualTo(version);
            assertThat(replay.history().getFirst().attachment().checksum()).isEqualTo(file.checksum());
        }
        String url = path+"/evidence/"+version;
        mvc.perform(get(url)).andExpect(status().isUnauthorized());
        mvc.perform(get(url).cookie(new Cookie(AuthController.COOKIE_NAME,tokens.issue(colleague))))
                .andExpect(status().isForbidden());
        mvc.perform(get(url).cookie(reviewer)).andExpect(status().isOk()).andExpect(content().bytes(CSV))
                .andExpect(header().string("X-Content-Type-Options","nosniff"))
                .andExpect(header().string("Cache-Control","no-store"))
                .andExpect(header().exists("Content-Disposition"));
        assertThat(db.queryForObject("select count(*) from team_evidence_access where tenant_id=?",Long.class,tenant)).isEqualTo(2);
        try (var ignored = ActorContext.bind("default")) {
            var other = org.create(new CreateTenant("其他组织",key(),true));
            assertThatThrownBy(() -> evidence.download(other.id(),task.id,version)).isInstanceOf(AccessDeniedException.class);
            db.update("update team_output_evidence set content=? where tenant_id=? and task_id=?",new byte[]{1},tenant,task.id);
            assertThatThrownBy(() -> evidence.download(tenant,task.id,version)).hasMessageContaining("完整性");
        }
    }

    @Test void previewIsScopedToOneSharedVersionAndEscapesUntrustedCellText() throws Exception {
        long version;
        try (var ignored = ActorContext.bind(employee)) {
            var source = csv("报告", "地区,合计\n<华东>,42\n".getBytes(StandardCharsets.UTF_8), "{}");
            version = tasks.act(tenant, task.id, command("SUBMIT", select(source))).task().version;
            deliverables.delete(source.id());
        }
        var route = "/api/teamops/"+tenant+"/tasks/"+task.id+"/evidence/"+version+"/rendered-preview";
        var reviewer = new Cookie(AuthController.COOKIE_NAME,tokens.issue("default"));
        mvc.perform(get(route)).andExpect(status().isUnauthorized());
        mvc.perform(get(route).cookie(new Cookie(AuthController.COOKIE_NAME,tokens.issue(colleague))))
                .andExpect(status().isForbidden());
        mvc.perform(get(route).param("index","1").cookie(reviewer)).andExpect(status().isForbidden());
        var html = mvc.perform(get(route).cookie(reviewer)).andExpect(status().isOk())
                .andExpect(header().string("Cache-Control","private, no-store"))
                .andExpect(header().string("X-Frame-Options","SAMEORIGIN"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(html).contains("&lt;华东&gt;", "<td>42</td>").doesNotContain("<华东>", project);
        assertThat(db.queryForObject("select count(*) from team_evidence_access where tenant_id=?",Long.class,tenant)).isEqualTo(1);
    }

    @Test void reassigningRevokesReadAccessAndProgressCanIncludeBothLinkAndOutput() {
        try (var ignored = ActorContext.bind(employee)) {
            var progress = new Command("PROGRESS",task.version,key(),true,"",70,"已复核","",null,
                    "https://example.org/report","",null,"",null,null,null,select(file));
            var result = tasks.act(tenant,task.id,progress);
            var activity = result.history().getFirst();
            assertThat(activity.attachment().checksum()).isEqualTo(file.checksum());
            assertThat(activity.evidenceUrl()).isEqualTo(progress.evidenceUrl());
            task = result.task();
        }
        try (var ignored = ActorContext.bind("default")) {
            tasks.act(tenant,task.id,new Command("ASSIGN",task.version,key(),true,"交接",null,"","",null,
                    "","",null,colleague,null,null,null));
        }
        try (var ignored = ActorContext.bind(employee)) {
            assertThatThrownBy(() -> evidence.download(tenant,task.id,task.version)).isInstanceOf(AccessDeniedException.class);
        }
        try (var ignored = ActorContext.bind(colleague)) {
            assertThat(evidence.download(tenant,task.id,task.version).bytes()).isEqualTo(CSV);
        }
    }

    @Test void failsClosedForMissingConsentWrongOwnerStaleVersionAndCorruptBytes() throws Exception {
        OutputSelection foreign;
        try (var ignored = ActorContext.bind(colleague)) {
            var other = projects.create("无权使用","").id();
            foreign = select(deliverables.importArtifact(other,null,"报告","csv","{}",
                    new MockMultipartFile("file","other.csv","text/csv",CSV)));
        }
        try (var ignored = ActorContext.bind(employee)) {
            var no = new OutputSelection(project,file.id(),1,file.checksum(),false);
            assertThatThrownBy(() -> tasks.act(tenant,task.id,command("SUBMIT",no))).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> tasks.act(tenant,task.id,command("SUBMIT",foreign))).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(() -> tasks.act(tenant,task.id,command("BLOCK",select(file)))).isInstanceOf(IllegalArgumentException.class);
            var changed = deliverables.createEditedVersion(file.id(),1,"b,c\n2,3\n".getBytes(StandardCharsets.UTF_8));
            assertThatThrownBy(() -> tasks.act(tenant,task.id,command("PROGRESS",select(file)))).isInstanceOf(IllegalStateException.class);
            Files.write(deliverables.path(file.id(),2),CSV);
            assertThatThrownBy(() -> tasks.act(tenant,task.id,command("PROGRESS",select(changed))))
                    .hasMessageContaining("完整性");
            assertThat(tasks.detail(tenant,task.id).task().version).isEqualTo(task.version);
        }
    }

    @Test void technicalArtifactsSensitiveSpecsAndUnsupportedFormatsAreNeverShared() {
        try (var ignored = ActorContext.bind(employee)) {
            var restricted = csv("预算",CSV,"{\"sensitive\":true}");
            var formula = csv("表格","item,number\nA,=1+1".getBytes(StandardCharsets.UTF_8),"{}");
            var slides = deliverables.importArtifact(project,null,"网页演示","html_slides","{}",
                    new MockMultipartFile("file","index.html","text/html","<html/>".getBytes(StandardCharsets.UTF_8)));
            db.update("""
                    insert into technical_artifact(owner_kind,owner_id,part_key,project_id,resource_id,resource_version,
                    content_hash,created_at) values('TEST',?,'part',?,?,1,?,?)
                    """,key(),project,file.id(),file.checksum(),Timestamp.from(Instant.now()));
            assertThat(evidence.outputs(tenant,task.id,project,"",1).items())
                    .extracting(TeamEvidence.Output::resourceId).containsExactly(formula.id());
            for (var invalid : List.of(file,restricted,slides)) {
                assertThatThrownBy(() -> tasks.act(tenant,task.id,command("SUBMIT",select(invalid))))
                        .isInstanceOf(AccessDeniedException.class);
            }
            assertThatThrownBy(() -> tasks.act(tenant,task.id,command("SUBMIT",select(formula))))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test void reopenedOldAndPendingCopiesCannotUseThePickerOrDirectApi() {
        try (var ignored=ActorContext.bind(employee)) {
            var second=csv("改名后的副本",CSV,"{}");
            db.update("""
                    insert into assistant_crew_delivery(resource_id,version_number,owner_id,checksum,bound_task,state)
                    values(?,1,?,?,false,'LEGACY')
                    """,file.id(),employee,file.checksum());
            for (String state:List.of("LEGACY","CHECK","BLOCKED")) {
                db.update("update assistant_crew_delivery set state=? where resource_id=?",state,file.id());
                assertThat(evidence.outputs(tenant,task.id,project,"",1).items()).isEmpty();
                for (var copy:List.of(second,file))
                    assertThatThrownBy(()->tasks.act(tenant,task.id,command("SUBMIT",select(copy))))
                            .isInstanceOf(AccessDeniedException.class);
            }
            db.update("update assistant_crew_delivery set state='VERIFIED' where resource_id=?",file.id());
            assertThat(evidence.outputs(tenant,task.id,project,"",1).items()).hasSize(2);
            assertThat(tasks.act(tenant,task.id,command("SUBMIT",select(file))).task().status).isEqualTo("SUBMITTED");
        }
    }

    @Test void staticOfficeContentAndFormatGuards() throws Exception {
        try (var document = new XWPFDocument(); var buffer = new ByteArrayOutputStream()) {
            document.createParagraph().createRun().setText("复核结果");
            document.write(buffer);
            TeamEvidencePolicy.validate("docx",buffer.toByteArray());
            assertThatThrownBy(() -> TeamEvidencePolicy.validate("pptx",buffer.toByteArray()))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> TeamEvidencePolicy.validate("pdf", CSV)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TeamEvidencePolicy.validate("csv", "password,value\nA,2".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TeamEvidencePolicy.validate("csv", "access_token,值\nA,2".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TeamEvidencePolicy.validate("csv", ",".repeat(16_384).getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(TeamEvidencePolicy.shareable("表格","{\"resource_type\":\"DATABASE_CONNECTION\"}")).isFalse();
    }
}
