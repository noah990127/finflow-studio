package com.finflow.studio.teamops;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The schema initializer runs once per replica, including after a deployment restart. */
@SpringJUnitConfig(TeamDeliveryUpgradeTest.Isolated.class)
class TeamDeliveryUpgradeTest extends TeamDatabaseTest {
    @Configuration static class Isolated {}

    @Test void existingPersonalDocumentsKeepTheirOwnStatusAfterRepeatedInitialization(@Autowired Environment env) {
        var source = new DriverManagerDataSource(
                env.getProperty("spring.datasource.url","jdbc:h2:mem:"+UUID.randomUUID()+";MODE=PostgreSQL;DB_CLOSE_DELAY=-1"),
                env.getProperty("spring.datasource.username","sa"),env.getProperty("spring.datasource.password",""));
        var init = new ResourceDatabasePopulator(new ClassPathResource("schema.sql"));
        init.setSqlScriptEncoding(StandardCharsets.UTF_8.name());
        init.execute(source);
        var db = new JdbcTemplate(source);
        db.update("""
            insert into project(id,name,owner_id,status,created_at,updated_at)
            values('p','复核组','employee','ACTIVE',current_timestamp,current_timestamp)
            """);
        for (String file : new String[]{"old","personal","checked"}) {
            db.update("""
                insert into deliverable_resource(id,project_id,name,format,current_version,status,created_at,updated_at)
                values(?,'p',?,'docx',1,'READY',current_timestamp,current_timestamp)
                """,file,file);
            db.update("""
                insert into deliverable_version(id,resource_id,version_number,storage_path,size_bytes,checksum,source_spec_json,created_at)
                values(?,?,1,?,100,?,?,current_timestamp)
                """,file,file,file,"sha256:"+file,file.equals("personal")?"{}":"{\"presentation_brief\":{\"crewRun\":\"r1\"}}");
        }
        db.update("""
            insert into assistant_crew_delivery(resource_id,version_number,owner_id,checksum,run_id,bound_task,state)
            values('checked',1,'employee','sha256:checked','r1',false,'VERIFIED')
            """);
        init.execute(source);
        init.execute(source);
        assertThat(db.queryForList("""
            select state from assistant_crew_delivery where owner_id='employee' order by resource_id
            """,String.class)).containsExactly("VERIFIED","LEGACY");
        assertThat(db.queryForObject("""
            select bound_task from assistant_crew_delivery where resource_id='old' and checksum='sha256:old'
            """,Boolean.class)).isTrue();
        assertThat(db.queryForObject("select count(*) from deliverable_version",Integer.class)).isEqualTo(3);
        assertThatThrownBy(() -> db.update("update assistant_crew_delivery set state='INVALID' where resource_id='old'"))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
    }
}
