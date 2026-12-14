package com.finflow.studio.assistant;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

class RunObservationsTest {
    @Test void scopesRunsAndAggregatesKnownUsageWithoutDoubleCountingCacheOrDuplicateReceipts() {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:observations;MODE=PostgreSQL;DB_CLOSE_DELAY=-1","sa","");
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);
        var jdbc=JdbcClient.create(ds);
        jdbc.sql("insert into project(id,name,description,status,created_at,updated_at) values('p','p','','ACTIVE',current_timestamp,current_timestamp)").update();
        jdbc.sql("insert into assistant_session(id,project_id,title,status,created_at,updated_at) values('s','p','s','ACTIVE',current_timestamp,current_timestamp)").update();
        var metrics=new RunObservations(jdbc);
        metrics.record("s","run","report",false,Map.of("type","model_start","callId","a","model","m"));
        var start=Map.<String,Object>of("type","model_start","callId","b","model","m","attempt",2);
        metrics.record("s","run","report",false,start);
        metrics.record("s","run","report",false,start);
        var event=Map.<String,Object>of("type","usage","callId","b","inputTokens",120,"outputTokens",30,"cachedInputTokens",80);
        metrics.record("s","run","report",true,event);
        metrics.record("s","run","report",true,event);
        assertThat(metrics.usage("other","run")).isEmpty();
        assertThat(metrics.usage("s","another")).isEmpty();
        assertThat(metrics.usage("s","run")).containsExactly(new RunObservations.Usage("report","m",2,1,120,30,80,1,1,150));
        jdbc.sql("insert into assistant_run(id,session_id,plan_id,idempotency_key,trace_id,status,created_at) values('design','s','plan','once','trace','SUCCEEDED',current_timestamp)").update();
        jdbc.sql("insert into fixed_work_definition(id,project_id,session_id,source_run_id,version,definition_json,content_hash,created_at) values('def','p','s','design',1,'{}','hash',current_timestamp)").update();
        jdbc.sql("insert into fixed_work_run(id,definition_id,session_id,request_id,status,snapshot_json,stages_json,created_at,finished_at) values('run','def','s','request','SUCCEEDED','{}','[]',current_timestamp,current_timestamp)").update();
        jdbc.sql("insert into guided_attempt_observation values('task','run','send','REPLAY','ACCEPTED',current_timestamp,current_timestamp)").update();
        assertThat(metrics.usage("s","run")).contains(new RunObservations.Usage("send","Playwright",0,0,0,0,0,0,0,0));
    }
}
