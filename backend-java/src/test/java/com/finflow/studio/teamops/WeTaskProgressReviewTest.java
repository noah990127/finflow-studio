package com.finflow.studio.teamops;

import com.finflow.studio.assistant.CrewArtifacts;
import com.finflow.studio.assistant.CrewDeliveryCheck;
import com.finflow.studio.assistant.CrewDeliveryCheck.State;
import com.finflow.studio.assistant.WeTaskCrewSessions.Reviewed;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Exercise the real schema, the pre-queue decision and the adapter's independent lease check. */
@SpringJUnitConfig(WeTaskProgressReviewTest.Isolated.class)
class WeTaskProgressReviewTest extends TeamDatabaseTest {
    @Configuration static class Isolated {}

    @Test void onlyCleanCompletionCanPublishTheReadyMilestone(@Autowired Environment env) {
        var source=new SingleConnectionDataSource(
                env.getProperty("spring.datasource.url","jdbc:h2:mem:"+UUID.randomUUID()+";MODE=PostgreSQL;DB_CLOSE_DELAY=-1"),
                env.getProperty("spring.datasource.username","sa"),env.getProperty("spring.datasource.password",""),true);
        try {
            exercise(source);
        } finally {
            source.destroy();
        }
    }

    private void exercise(SingleConnectionDataSource source) {
        var init=new ResourceDatabasePopulator();
        init.setSqlScriptEncoding("UTF-8");
        for (String schema:List.of("schema","team-org","team-events","team-meetings","team-tasks","team-notices","team-connectors"))
            init.addScript(new ClassPathResource(schema+".sql"));
        init.execute(source);
        var db=new JdbcTemplate(source);
        seed(db);
        var json=JsonMapper.builder().build();
        var guard=new WeTaskAutomationGuard(db,null,null,json);
        var output=new CrewArtifacts.Output("p","doc",1,"sha256:"+"a".repeat(64),"核验报告","docx");
        var manifest=List.of(new Reviewed("doc",1,output.checksum()));
        assertThat(guard.canDeliver("j","me","alice","org","P","W")).isTrue();
        assertThat(guard.readyForProgress("j","alice")).isFalse();
        db.update("update assistant_crew_run set status='SUCCEEDED'");
        assertThat(guard.readyForProgress("j","alice")).isFalse();
        for (String legacy:List.of("null","{",json.writeValueAsString(Map.of("output",output,"automationId","j","submitted",false,"wetaskVersion",1)))) {
            db.update("update assistant_crew_run set work_json=?",legacy);
            assertThat(guard.canDeliver("j","me","alice","org","P","W")).isFalse();
        }
        for (State state:List.of(State.CLEAR,State.CHECK,State.VERIFIED,State.BLOCKED)) {
            var check=new CrewDeliveryCheck(state,manifest,state==State.CLEAR?List.of():List.of("需核验"),
                    state==State.VERIFIED?"采购单第三项已核实":null,state==State.VERIFIED?Instant.now():null);
            var work=json.writeValueAsString(Map.of("output",output,"automationId","j","submitted",false,"wetaskVersion",1,"deliveryCheck",check));
            db.update("update assistant_crew_run set work_json=?",work);
            assertThat(guard.readyForProgress("j","alice")).as(state.name()).isEqualTo(state==State.CLEAR);
            assertThat(guard.readyForProgress("j","bob")).isFalse();
            assertThat(guard.canDeliver("j","me","alice","org","P","W")).as(state.name()).isEqualTo(state==State.CLEAR);
            if (state==State.CLEAR) assertThat(guard.pauseUnverified("j","alice")).isFalse();
        }
        assertThat(guard.pauseUnverified("j","alice")).isTrue();
        assertThat(db.queryForObject("select state from team_wetask_auto_job",String.class)).isEqualTo("REVIEW");
        assertThat(db.queryForList("select state from team_wetask_personal_action",String.class))
                .containsExactlyInAnyOrder("REVOKED","LEASED","UNCERTAIN","SENT");
        assertThat(guard.canDeliver("j","me","alice","org","P","W")).isFalse();
    }

    private void seed(JdbcTemplate db) {
        db.update("insert into user_account(username,password_hash,role,created_at) values('alice','unused','USER',current_timestamp)");
        db.update("insert into project(id,name,owner_id,status,created_at,updated_at) values('p','个人','alice','ACTIVE',current_timestamp,current_timestamp)");
        db.update("insert into assistant_session(id,project_id,default_user_id,title,status,created_at,updated_at) values('s','p','alice','准备','ACTIVE',current_timestamp,current_timestamp)");
        db.update("insert into assistant_crew(id,owner_id,name,name_key,roles_json,version,updated_at) values('m','alice','核算','核算','[]',1,current_timestamp)");
        db.update("""
                insert into assistant_crew_run(id,session_id,owner_id,request_id,request_hash,name,title,
                         members_json,crew_json,input_text,outputs_json,completed,total,status,created_at)
                values('r','s','alice','req','hash','核算','核算','[]','{}','','[]',1,1,'RUNNING',current_timestamp)
                """);
        db.update("insert into team_tenant(id,name,created_by,created_at,bootstrap_request) values('org','核验','alice',current_timestamp,'reg')");
        db.update("insert into team_member(tenant_id,username,display_name,role,position_name,enabled,version) values('org','alice','Alice','MEMBER','',true,1)");
        db.update("""
                insert into team_wetask_todo_read(id,tenant_id,username,member_version,session_version,employee_hash,state,requested_at,expires_at,visible_id)
                values('read','org','alice',1,1,'emp','READY',current_timestamp,current_timestamp,'batch')
                """);
        db.update("""
                insert into team_wetask_todo_item(read_id,batch_id,external_id,project_key,project_name,title,status,priority,requirements_hash,permitted_actions)
                values('read','batch','W','P','费用','核算','处理中','P2','key','PROGRESS,SUBMIT')
                """);
        db.update("insert into team_wetask_auto_policy(tenant_id,actor,identity_hash,enabled) values('org','alice','me',true)");
        db.update("""
                insert into team_wetask_auto_job(id,tenant_id,actor,employee_hash,identity_hash,project_key,external_id,source_version,
                      requirements_hash,state,member_id,member_version,session_id,run_id)
                values('j','org','alice','emp','me','P','W',1,'key','RUNNING','m',1,'s','r')
                """);
        for (String state:List.of("QUEUED","LEASED","UNCERTAIN","SENT"))
            db.update("""
                    insert into team_wetask_personal_action(id,tenant_id,actor,identity_hash,employee_id,request_id,request_hash,
                         project_key,external_id,source_version,operation,progress,state,due_at,created_at,updated_at,automation_id)
                    values(?,'org','alice','me','emp',?,'test','P','W',1,'PROGRESS',80,?,current_timestamp,current_timestamp,current_timestamp,'j')
                    """,state,state,state);
    }
}
