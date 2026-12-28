package com.finflow.studio.teamops;

import com.finflow.studio.assistant.BrowserAuthorizationService;
import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.worker.WorkerClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class WeTaskBrowserReaderTest {
    static final String PAGE="https://report.example.org/weekly";
    private final TeamDevices devices=mock(TeamDevices.class);
    private final WorkerClient worker=mock(WorkerClient.class);
    private final JdbcTemplate db=new JdbcTemplate(new DriverManagerDataSource(
            "jdbc:h2:mem:"+UUID.randomUUID()+";MODE=PostgreSQL;DB_CLOSE_DELAY=-1"));
    private final BrowserAuthorizationService grants=new BrowserAuthorizationService(JdbcClient.create(db),worker,new ObjectMapper());
    private final WeTaskBrowserReader reader=new WeTaskBrowserReader(devices,worker,grants,db);

    @BeforeEach void schema() {
        db.execute("""
                create table browser_user_grant(id varchar,owner_id varchar,scope_key varchar,kind varchar,status varchar,
                  expires_at timestamp with time zone)
                """);
        db.execute("""
                create table browser_authorized_session(session_id varchar,owner_id varchar,grant_id varchar,
                  created_at timestamp with time zone default current_timestamp)
                """);
        db.execute("""
                create table browser_authorization_audit(id varchar,owner_id varchar,grant_id varchar,step_id varchar,
                  event varchar,label varchar,created_at timestamp with time zone)
                """);
    }

    private void grant(String actor,String session,String url) {
        var scope=grants.scope("browser.open",Map.of("url",url));
        db.update("insert into browser_user_grant values(?,?,?,'WEBSITE','ACTIVE',?)",
                session,actor,scope.key(),TeamDevices.time(Instant.now().plusSeconds(120)));
        db.update("insert into browser_authorized_session(session_id,owner_id,grant_id) values(?,?,?)",
                session,actor,session);
    }

    private TeamDevices.Device device(int version) {
        return new TeamDevices.Device("desktop",new TeamDevices.Owner("org","alice",1,1),"ACTIVE","hash",
                List.of(),List.of(),Instant.now().plusSeconds(300),"EXPORT",new TeamDevices.Grants(false,false,true,version));
    }

    private Map<String,Object> answer(String session) {
        return Map.of("device","desktop","tenant","org","session",session,"url",PAGE,"text","January\t280");
    }

    @Test void onlyCanonicalHttpsPagesAndNoServerRunner() {
        assertThat(WeTaskBrowserReader.validate("")).isEmpty();
        assertThat(WeTaskBrowserReader.validate("https://Report.example.org:443/weekly")).isEqualTo(PAGE);
        for (String address:List.of("http://report.example.org",PAGE+"?secret=1",PAGE+"#other",
                "https://alice@report.example.org",PAGE+"/../other",PAGE+"%2Fanything",PAGE+"//index",
                "https://127.0.0.1",PAGE+"/logout","https://intranet:8080/",PAGE+"/submit")) {
            assertThatThrownBy(()->WeTaskBrowserReader.validate(address)).isInstanceOf(IllegalArgumentException.class)
                    .hasMessageNotContaining(address);
        }
        var oldRunner=new WorkerClient("http://127.0.0.1:1");
        ReflectionTestUtils.setField(oldRunner,"browserMode","server");
        assertThatThrownBy(()->oldRunner.browser("crew/read",Map.of()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("本人电脑");
    }

    @Test void userOrganizationAndConsentMustMatchBeforeDispatch() {
        when(devices.browserDevice("alice",null)).thenReturn(Optional.of(device(1)));
        assertThatThrownBy(()->reader.readWithProof("org",PAGE,()->{})).isInstanceOf(AccessDeniedException.class);
        try(var ignored=ActorContext.bind("alice")) {
            assertThatThrownBy(()->reader.readWithProof("other",PAGE,()->{})).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(()->reader.readWithProof("org",PAGE,()->{throw new AccessDeniedException("revoked");}))
                    .isInstanceOf(AccessDeniedException.class);
        }
        verifyNoInteractions(worker);
    }

    @Test void onlyCurrentOwnersLiveSessionsOnExactOriginCanBeReused() {
        when(devices.browserDevice("alice",null)).thenReturn(Optional.of(device(1)));
        grant("alice","mine",PAGE);
        grant("bob","bob",PAGE);
        grant("alice","other","https://other.example.org/");
        grant("alice","revoked",PAGE);
        db.update("update browser_user_grant set status='REVOKED' where id='revoked'");
        try(var ignored=ActorContext.bind("alice")) {
            var request=Map.of("owner","alice","tenant","org","device","desktop","url",PAGE,"sessions",List.of("mine"));
            when(worker.browser("crew/read",request)).thenReturn(answer("mine"));
            var checks=new AtomicInteger();
            assertThat(reader.readWithProof("org",PAGE,checks::incrementAndGet).text()).isEqualTo("January\t280");
            assertThat(checks.get()).isGreaterThanOrEqualTo(2);
            assertThat(db.queryForObject("select label from browser_authorization_audit",String.class))
                    .contains("wetask.page.read").doesNotContain(PAGE,"January");
            when(worker.browser("crew/read",request)).thenReturn(answer("bob"));
            assertThatThrownBy(()->reader.readWithProof("org",PAGE,()->{})).isInstanceOf(AccessDeniedException.class);
        }
    }

    @Test void queuedResultsRequireUnchangedDeviceWebsiteGrantAndPageBeforeModelUse() {
        when(devices.browserDevice("alice",null)).thenReturn(Optional.of(device(1)));
        grant("alice","remembered",PAGE);
        try(var ignored=ActorContext.bind("alice")) {
            when(worker.browser(eq("crew/read"),any())).thenReturn(answer("remembered")).thenReturn(answer(""));
            var signed=reader.readWithProof("org",PAGE,()->{});
            var plain=reader.readWithProof("org",PAGE,()->{});
            assertThat(signed.proof()).isNotEqualTo(plain.proof()).doesNotContain("remembered",PAGE,"January");
            reader.requireProof("org",PAGE,signed.proof());
            reader.requireProof("org",PAGE,plain.proof());
            assertThatThrownBy(()->reader.requireProof("org",PAGE+"/other",plain.proof()))
                    .isInstanceOf(AccessDeniedException.class);
            db.update("update browser_user_grant set status='REVOKED'");
            assertThatThrownBy(()->reader.requireProof("org",PAGE,signed.proof()))
                    .isInstanceOf(AccessDeniedException.class);
            when(devices.browserDevice("alice",null)).thenReturn(Optional.of(device(2)));
            assertThatThrownBy(()->reader.requireProof("org",PAGE,plain.proof()))
                    .isInstanceOf(AccessDeniedException.class);
            verify(worker,times(2)).browser(eq("crew/read"),any());
        }
    }

    @Test void revocationOrNavigationDuringReadDiscardsResult() {
        when(devices.browserDevice("alice",null)).thenReturn(Optional.of(device(1)));
        grant("alice","mine",PAGE);
        try(var ignored=ActorContext.bind("alice")) {
            when(worker.browser(eq("crew/read"),any())).thenAnswer(call->{
                db.update("update browser_user_grant set status='REVOKED'");
                return answer("mine");
            });
            assertThatThrownBy(()->reader.readWithProof("org",PAGE,()->{})).isInstanceOf(AccessDeniedException.class);
            var moved=new java.util.HashMap<>(answer(""));
            moved.put("url",PAGE+"/private");
            when(worker.browser(eq("crew/read"),any())).thenReturn(moved);
            assertThatThrownBy(()->reader.readWithProof("org",PAGE,()->{})).isInstanceOf(AccessDeniedException.class);
            when(devices.browserDevice("alice",null)).thenReturn(Optional.of(device(1))).thenReturn(Optional.of(device(2)));
            when(worker.browser(eq("crew/read"),any())).thenReturn(answer(""));
            assertThatThrownBy(()->reader.readWithProof("org",PAGE,()->{})).isInstanceOf(AccessDeniedException.class);
        }
    }
}
