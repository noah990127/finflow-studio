package com.finflow.studio.teamops;

import com.finflow.studio.auth.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import static com.finflow.studio.teamops.TeamDeviceQueue.*;
import static com.finflow.studio.teamops.TeamDevices.*;
import static com.finflow.studio.teamops.TeamOrgService.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(properties={
        "spring.datasource.url=jdbc:h2:mem:devices;MODE=PostgreSQL;DB_CLOSE_DELAY=-1",
        "finflow.auth.enabled=true","finflow.teamops.scan-start-ms=3600000",
        "finflow.teamops.devices-enabled=true","finflow.storage.root=./target/desktop-grants"
})
class TeamDevicesTest extends TeamDatabaseTest {
    @Autowired TeamDevices devices;
    @Autowired TeamDeviceQueue queue;
    @Autowired TeamDeviceBindings bindings;
    @Autowired TeamSeriesAutomation series;
    @Autowired TeamDeviceResults results;
    @Autowired TeamMeetings meetings;
    @Autowired TaskService tasks;
    @Autowired FixedAccountService accounts;
    @Autowired TeamOrgService org;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate db;
    ActorContext.Scope current;
    String tenant, project, other;
    record Client(String id,String auth) {}

    @BeforeEach void start() {
        current=ActorContext.bind("default");
        tenant=org.create(new CreateTenant("研发",uuid(),true)).id();
        other=accounts.accept(accounts.invite("u"+uuid(),false).token(),uuid());
        org.member(tenant,new EditMember(other,"员工","MEMBER","","技术",List.of(),"",true,List.of(),0,uuid(),true));
        project=org.project(tenant,new EditProject("","季度复盘","","default","汇总","ACTIVE",List.of(other),
                null,null,List.of(),0,0,uuid(),true)).id();
    }
    @AfterEach void close() { current.close(); }

    Enrol enrol(String code) {
        byte[] bytes=new byte[32];
        new java.security.SecureRandom().nextBytes(bytes);
        return new Enrol(code,"工作电脑",Base64.getUrlEncoder().withoutPadding().encodeToString(bytes),
                List.of("LIST","IMPORT","SEND"),List.of("core"),"CLI");
    }
    @Test void quickPairRequiresMatchingAccountValidHashAndSingleUse() {
        var request=enrol("ABCDEFGHIJKLMNOPQRST");
        var challenge=hash(request.code());
        assertThatThrownBy(()->devices.quickPair(tenant,challenge,hash(challenge+":user:"+other)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->devices.quickPair(tenant,request.code(),null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->devices.pair(request)).isInstanceOf(SecurityException.class);
        devices.quickPair(tenant,challenge,hash(challenge+":user:default"));
        var paired=devices.pair(request);
        assertThat(paired.actor()).isEqualTo("default");
        assertThatThrownBy(()->devices.pair(request)).isInstanceOf(SecurityException.class);
    }

    Client pair() {
        var req=enrol(devices.pairing(tenant,null).code());
        var res=devices.pair(req);
        assertThat(res.actor()).isEqualTo(ActorContext.current());
        assertThat(res.tenantName()).isEqualTo("研发");
        devices.approve(tenant,res.deviceId(),res.fingerprint());
        return new Client(res.deviceId(),"Bearer "+res.deviceId()+"."+req.secret());
    }
    Command date() {
        return new Command(uuid(),true,"LIST","2026-03-20",null,null,null,null,false,false,null,null,null);
    }
    Command extract(String list,String id,boolean consent) {
        return new Command(uuid(),true,"IMPORT",null,list,id,project,"",consent,false,null,null,null);
    }
    Command send(String target) {
        return new Command(uuid(),true,"SEND",null,null,null,null,null,null,null,target,"仅限内部资料",null);
    }
    TeamDeviceResults.Receipt response(Lease lease,Object result) {
        return new TeamDeviceResults.Receipt(lease.id(),lease.lease(),"SUCCESS",json.valueToTree(result));
    }
    String list(Client c) {
        return list(c,Map.of("id","mtg-1","title","季度复盘","heldAt","2026-03-20T10:00:00+08:00"));
    }
    String list(Client c,Map<String,String> item) {
        String id=queue.submit(tenant,c.id(),date());
        var lease=queue.claim(c.auth()).job();
        var result=response(lease,Map.of("meetings",List.of(item)));
        results.submit(c.auth(),result);
        results.submit(c.auth(),result);
        return id;
    }
    @Test void personalWeTaskCheckIsScopedLeasedAndRequiresCurrentIdentity(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tmp) throws Exception {
        var file=tmp.resolve("policy.json");
        var key=uuid();
        java.nio.file.Files.writeString(file,json.writeValueAsString(Map.of("tenants",Map.of(tenant,
                Map.of("wetaskToken",key,"people",Map.of(other,Map.of("employeeId","worker7")))))));
        var service=new WeTaskAccounts(devices,new EnterprisePolicy(file.toString(),json),db);
        String auth="Bearer "+key;
        try (var ignored=ActorContext.bind(other)) {
            var req=enrol(devices.pairing(tenant,null).code());
            var d=devices.pair(new Enrol(req.code(),req.name(),req.secret(),req.capabilities(),req.targets(),"CLI",true));
            var id=d.deviceId();
            assertThatThrownBy(()->service.checkAccount(tenant,id,Map.of())).isInstanceOf(AccessDeniedException.class);
            devices.approve(tenant,id,d.fingerprint(),new Grants(true,false,false,0));
            assertThat(service.checkAccount(tenant,id,Map.of()).state()).isEqualTo("CHECKING");
            assertThatThrownBy(()->service.claim(tenant,"Bearer "+uuid())).isInstanceOf(AccessDeniedException.class);
            var job=service.claim(tenant,auth);
            assertThat(job.employeeId()).isEqualTo("worker7");
            assertThat(service.claim(tenant,auth).leaseId()).isNull();
            var wrong=new WeTaskAccounts.Receipt(job.leaseId(),"CONNECTED","different");
            service.receipt(tenant,auth,wrong);
            assertThatThrownBy(()->service.receipt(tenant,auth,wrong)).isInstanceOf(AccessDeniedException.class);
            assertThat(service.checkAccount(tenant,id,Map.of()).state()).isEqualTo("MISMATCH");
            db.update("update team_wetask_device_account set expires_at=? where device_id=?",time(Instant.now().minusSeconds(1)),id);
            service.checkAccount(tenant,id,Map.of());
            var second=service.claim(tenant,auth);
            service.receipt(tenant,auth,new WeTaskAccounts.Receipt(second.leaseId(),"CONNECTED","worker7"));
            assertThat(service.checkAccount(tenant,id,Map.of()).state()).isEqualTo("CONNECTED");
            try (var otherActor=ActorContext.bind("default")) {
                assertThatThrownBy(()->service.checkAccount(tenant,id,Map.of())).isInstanceOf(AccessDeniedException.class);
            }
            db.update("update team_wetask_device_account set expires_at=? where device_id=?",time(Instant.now().minusSeconds(1)),id);
            service.checkAccount(tenant,id,Map.of());
            var last=service.claim(tenant,auth);
            devices.revoke(tenant,id);
            assertThatThrownBy(()->service.receipt(tenant,auth,new WeTaskAccounts.Receipt(last.leaseId(),"CONNECTED","worker7")))
                    .isInstanceOf(AccessDeniedException.class);
        }
    }

    @Test void onePairSeparateGrantsAndImmediateRevocation() {
        try (var ignored=ActorContext.bind(other)) {
            var req=enrol(devices.pairing(tenant,null).code());
            var d=devices.pair(new Enrol(req.code(),req.name(),req.secret(),req.capabilities(),req.targets(),"CLI",true));
            var id=d.deviceId();
            String auth="Bearer "+id+"."+req.secret(), digest=hash(browserKey(req.secret()));
            assertThat(devices.browserDevice(null,digest)).isEmpty();
            assertThatThrownBy(()->devices.approve(tenant,id,d.fingerprint())).isInstanceOf(IllegalArgumentException.class);
            devices.approve(tenant,id,d.fingerprint(),new Grants(false,false,true,0));
            assertThat(devices.browserDevice(null,digest).orElseThrow().owner().actor()).isEqualTo(other);
            assertThat(devices.browserDevice(null,hash(req.secret()))).isEmpty();
            assertThatThrownBy(()->queue.submit(tenant,id,date())).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->queue.submit(tenant,id,send("core"))).isInstanceOf(AccessDeniedException.class);
            devices.permissions(tenant,id,d.fingerprint(),new Grants(true,false,false,1));
            assertThat(devices.browserDevice(null,digest)).isEmpty();
            assertThatThrownBy(()->devices.permissions(tenant,id,d.fingerprint(),new Grants(true,true,true,1)))
                    .isInstanceOf(IllegalArgumentException.class);
            queue.submit(tenant,id,date());
            devices.permissions(tenant,id,d.fingerprint(),new Grants(false,false,true,2));
            assertThat(queue.claim(auth).job()).isNull();
            assertThat(devices.browserDevice(other,null)).isPresent();
            devices.revoke(tenant,id);
            assertThat(devices.browserDevice(null,digest)).isEmpty();
        }
    }

    @Test void singleListingIsPrivateBoundToTheDeviceAndRevocable() {
        var desktop=pair();
        var id=list(desktop);
        var view=queue.listing(tenant,desktop.id(),id);
        assertThat(view.state()).isEqualTo("SUCCEEDED");
        assertThat(view.items()).extracting(MeetingTime::title).containsExactly("季度复盘");
        assertThat(json.writeValueAsString(view)).doesNotContain("mtg-1",desktop.id(),desktop.auth());
        assertThatThrownBy(()->queue.listing(tenant,uuid(),id)).isInstanceOf(com.finflow.studio.auth.AccessDeniedException.class);
        try(var ignored=ActorContext.bind(other)) {
            assertThatThrownBy(()->queue.listing(tenant,desktop.id(),id)).isInstanceOf(com.finflow.studio.auth.AccessDeniedException.class);
        }
        devices.revoke(tenant,desktop.id());
        assertThatThrownBy(()->queue.listing(tenant,desktop.id(),id)).isInstanceOf(com.finflow.studio.auth.AccessDeniedException.class);
    }

    String seriesList(Client c) {
        return list(c,Map.of("id","mtg-1","title","季度复盘","heldAt","2026-03-20T10:00:00+08:00","seriesId","Series-1"));
    }
    TeamDeviceBindings.Bind bind(String list,String scope,String target) {
        return new TeamDeviceBindings.Bind(uuid(),true,list,"mtg-1",scope,target,"");
    }
    TeamDeviceBindings.Remove remove() { return new TeamDeviceBindings.Remove(uuid(),true); }
    TeamSeriesAutomation.Edit automate(int version,boolean enabled) {
        return new TeamSeriesAutomation.Edit(uuid(),true,version,enabled,false,false,7,"提交核对结果");
    }
    String enableSeries(Client c) {
        String id=bindings.bind(tenant,c.id(),bind(seriesList(c),"SERIES",project));
        var edit=automate(0,true);
        series.edit(tenant,c.id(),id,edit);
        series.edit(tenant,c.id(),id,edit);
        // The meeting started after authorization. Move the grant back rather than sleeping in a test.
        db.update("update team_device_binding set auto_since=? where id=?",time(Instant.now().minusSeconds(3600)),id);
        return id;
    }
    TeamSeriesAutomation.Ready finished(String id,Instant held) {
        return new TeamSeriesAutomation.Ready(id,1,"mtg-1","Series-1","周期复盘",held,held.plusSeconds(60));
    }
    List<Job> imports() {
        return queue.panel(tenant).jobs().stream().filter(j->"IMPORT".equals(j.kind())).toList();
    }
    Command bound(String list,String id,String target,String binding) {
        return new Command(uuid(),true,"IMPORT",null,list,id,target,"",true,false,null,null,binding);
    }
    String newProject(String owner) {
        return org.project(tenant,new EditProject("","第二项目","",owner,"汇总","ACTIVE",List.of(other),
                null,null,List.of(),0,0,uuid(),true)).id();
    }
    Job job(String id) {
        return queue.panel(tenant).jobs().stream().filter(j->j.id().equals(id)).findFirst().orElseThrow();
    }
    void loseLease(String job) {
        db.update("update team_device_job set lease_until=? where id=?",time(Instant.now().minusSeconds(1)),job);
    }

    @Test void webChoiceAndDesktopMeetingSourceMustMatchBeforeAnyGrant() {
        var code=devices.pairing(tenant,null);
        assertThat(code.meetingSource()).isEqualTo("CLI");
        var cli=enrol(code.code());
        for (String source : Arrays.asList(null,"","EXPORT","UNKNOWN","SERVER","cli")) {
            // A sender with identical capabilities can still be using a folder for meetings.
            var wrong=new Enrol(code.code(),cli.name(),cli.secret(),cli.capabilities(),cli.targets(),source);
            assertThatThrownBy(()->devices.pair(wrong)).isInstanceOf(SecurityException.class);
        }
        assertThat(queue.panel(tenant).devices()).isEmpty();
        assertThatThrownBy(()->devices.pairing(tenant,"SERVER")).isInstanceOf(IllegalArgumentException.class);
        var paired=devices.pair(cli);
        assertThat(queue.panel(tenant).devices()).singleElement().satisfies(item -> {
            assertThat(item.meetingSource()).isEqualTo("CLI");
            assertThat(item.state()).isEqualTo("PENDING");
        });
        devices.approve(tenant,paired.deviceId(),paired.fingerprint());
        var export=devices.pairing(tenant,"EXPORT");
        assertThat(export.meetingSource()).isEqualTo("EXPORT");
        var other=enrol(export.code());
        assertThatThrownBy(()->devices.pair(other)).isInstanceOf(SecurityException.class);
        var folder=devices.pair(new Enrol(other.code(),other.name(),other.secret(),other.capabilities(),other.targets(),"EXPORT"));
        devices.approve(tenant,folder.deviceId(),folder.fingerprint());
        assertThat(queue.panel(tenant).devices()).extracting(Summary::meetingSource).containsExactlyInAnyOrder("CLI","EXPORT");
        var job=queue.submit(tenant,paired.deviceId(),date());
        assertThat(queue.claim("Bearer "+folder.deviceId()+"."+other.secret()).job()).isNull();
        assertThat(job(job).state()).isEqualTo("QUEUED");
        assertThat(queue.claim("Bearer "+paired.deviceId()+"."+cli.secret()).job().id()).isEqualTo(job);
    }

    @Test void legacyGrantsRemainVisibleButUnknownPendingGrantsCannotBeApproved() {
        var active=pair();
        var pending=devices.pair(enrol(devices.pairing(tenant,"CLI").code()));
        db.update("update team_device set meeting_source='UNKNOWN' where tenant_id=?",tenant);
        assertThatThrownBy(()->devices.approve(tenant,pending.deviceId(),pending.fingerprint()))
                .isInstanceOf(IllegalArgumentException.class);
        devices.revoke(tenant,pending.deviceId());
        assertThat(devices.status(active.auth(),false)).isEqualTo("ACTIVE");
        assertThat(queue.panel(tenant).devices()).filteredOn(d->d.id().equals(active.id()))
                .extracting(Summary::meetingSource).containsExactly("UNKNOWN");
    }

    @Test void singleUsePairingCannotDispatchBeforeFingerprintApproval() {
        var old=enrol(devices.pairing(tenant,null).code());
        var req=enrol(devices.pairing(tenant,null).code());
        assertThatThrownBy(()->devices.pair(old)).isInstanceOf(SecurityException.class);
        var pair=devices.pair(req);
        String auth="Bearer "+pair.deviceId()+"."+req.secret();
        assertThatThrownBy(()->devices.pair(req)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(()->devices.approve(tenant,pair.deviceId(),"incorrect")).isInstanceOf(IllegalArgumentException.class);
        assertThat(queue.claim(auth)).isEqualTo(new Claim("PENDING",null,null));
        assertThatThrownBy(()->queue.submit(tenant,pair.deviceId(),date())).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->queue.claim(auth+"x")).isInstanceOf(SecurityException.class);
        assertThat(json.writeValueAsString(queue.panel(tenant))).doesNotContain(req.secret(),req.code());
        db.update("update team_device set expires_at=? where id=?",time(Instant.now().minusSeconds(1)),pair.deviceId());
        devices.expire();
        assertThatThrownBy(()->queue.claim(auth)).isInstanceOf(SecurityException.class);
    }

    @Test void expiredHeartbeatIsHiddenUntilAnotherClaimAndOnlyTheCallingDeviceCanStop() {
        var first=pair();
        var second=pair();
        queue.claim(first.auth(),true);
        queue.claim(second.auth());
        db.update("update team_device set last_seen=? where id=?",time(Instant.now().minusSeconds(61)),first.id());
        assertThat(devices.status(first.auth(),false)).isEqualTo("ACTIVE");
        var stale=queue.panel(tenant).devices().stream().filter(d->d.id().equals(first.id())).findFirst().orElseThrow();
        assertThat(stale.online()).isFalse();
        assertThat(stale.runtimeMode()).isNull();
        queue.claim(first.auth(),true);
        devices.status(second.auth(),true);
        assertThat(queue.panel(tenant).devices()).filteredOn(Summary::online)
                .extracting(Summary::id,Summary::runtimeMode).containsExactly(tuple(first.id(),"LOGIN"));
        devices.revoke(tenant,first.id());
        assertThat(queue.panel(tenant).devices()).allMatch(d->!d.online() && d.runtimeMode()==null);
        assertThatThrownBy(()->devices.status(first.auth(),true)).isInstanceOf(SecurityException.class);
    }

    @Test void concurrentAccountsAndTwoPersonalDevicesNeverSubstituteOrShareResults() throws Exception {
        var alice=pair();
        var spare=pair();
        String job=queue.submit(tenant,alice.id(),date());
        Client bob;
        String bjob;
        try (var ignored=ActorContext.bind(other)) {
            bob=pair();
            assertThat(queue.panel(tenant).jobs()).isEmpty();
            assertThatThrownBy(()->queue.cancel(tenant,job)).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->devices.revoke(tenant,alice.id())).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->queue.submit(tenant,alice.id(),date())).isInstanceOf(AccessDeniedException.class);
            bjob=queue.submit(tenant,bob.id(),date());
        }
        try (var pool=Executors.newFixedThreadPool(3)) {
            var b=pool.submit(()->queue.claim(bob.auth()));
            var a=pool.submit(()->queue.claim(alice.auth()));
            assertThat(pool.submit(()->queue.claim(spare.auth())).get().job()).isNull();
            assertThat(b.get().job().id()).isEqualTo(bjob);
            var incoming=a.get().job();
            assertThat(incoming.id()).isEqualTo(job);
            var done=response(incoming,Map.of("meetings",List.of()));
            assertThatThrownBy(()->results.submit(bob.auth(),done)).isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(()->results.submit(spare.auth(),done)).isInstanceOf(IllegalStateException.class);
            results.submit(alice.auth(),done);
        }
        assertThat(queue.panel(tenant).jobs()).extracting(Job::id).containsExactly(job);
        var second=org.create(new CreateTenant("其他租户",uuid(),true)).id();
        assertThat(queue.panel(second).devices()).isEmpty();
        assertThatThrownBy(()->queue.submit(second,alice.id(),date())).isInstanceOf(AccessDeniedException.class);
    }

    @Test void importIsAConsentBoundPrivateDraftExactlyOnceAcrossMachines() {
        var first=pair();
        var second=pair();
        String list=list(first);
        assertThatThrownBy(()->queue.submit(tenant,second.id(),extract(list,"mtg-1",true))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->queue.submit(tenant,first.id(),extract(list,"mtg-1",false))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->queue.submit(tenant,first.id(),extract(list,"outside",true))).isInstanceOf(IllegalArgumentException.class);
        var command=extract(list,"mtg-1",true);
        var id=queue.submit(tenant,first.id(),command);
        assertThat(queue.submit(tenant,first.id(),command)).isEqualTo(id);
        var lease=queue.claim(first.auth()).job();
        assertThat(lease.input()).containsExactly(entry("meetingId","mtg-1"));
        var receipt=response(lease,Map.of("text","请员工明天交付需求方案。"));
        results.submit(first.auth(),receipt);
        results.submit(first.auth(),receipt);
        assertThatThrownBy(()->results.submit(first.auth(),response(lease,Map.of("text","篡改会议"))))
                .isInstanceOf(IllegalStateException.class);
        assertThat(job(id).state()).isEqualTo("SUCCEEDED");
        var meeting=meetings.detail(tenant,job(id).meetingId());
        assertThat(meeting.status).isEqualTo("DRAFT");
        assertThat(meeting.host).isEqualTo("default");
        assertThat(meeting.projectId).isEqualTo(project);
        assertThat(meeting.linkedTasks).isEmpty();
        assertThat(json.writeValueAsString(queue.panel(tenant))).doesNotContain("请员工");
        var another=list(second);
        assertThatThrownBy(()->queue.submit(tenant,second.id(),extract(another,"mtg-1",true)))
                .isInstanceOf(IllegalStateException.class);
        try (var ignored=ActorContext.bind(other)) {
            assertThatThrownBy(()->meetings.detail(tenant,meeting.id)).isInstanceOf(AccessDeniedException.class);
        }
    }

    @Test void seriesPersistsAcrossListingsAndOccurrenceOverridesOnlyTheSameInstant() {
        var c=pair();
        var first=seriesList(c);
        var command=bind(first,"SERIES",project);
        String series=bindings.bind(tenant,c.id(),command);
        assertThat(bindings.bind(tenant,c.id(),command)).isEqualTo(series);
        var secondProject=newProject("default");
        assertThatThrownBy(()->bindings.bind(tenant,c.id(),bind(first,"SERIES",secondProject)))
                .isInstanceOf(IllegalStateException.class);
        String once=bindings.bind(tenant,c.id(),bind(first,"OCCURRENCE",secondProject));
        assertThat(queue.panel(tenant).bindings()).extracting(TeamDeviceBindings.Binding::id,TeamDeviceBindings.Binding::projectId)
                .containsExactlyInAnyOrder(tuple(once,secondProject),tuple(series,project));
        db.update("update team_device_job set expires_at=? where id=?",time(Instant.now().minusSeconds(1)),first);
        queue.cleanup();
        assertThat(job(first).meetings()).isEmpty();
        String repeated=list(c,Map.of("id","mtg-1","title","改名","heldAt","2026-03-20T02:00:00Z","seriesId","Series-1"));
        var item=job(repeated).meetings().getFirst();
        assertThat(item.bindingId()).isEqualTo(once);
        assertThat(item.seriesBindingId()).isEqualTo(series);
        String later=list(c,Map.of("id","mtg-1","title","季度复盘","heldAt","2026-03-21T02:00:00Z","seriesId","Series-1"));
        assertThat(job(later).meetings().getFirst().bindingId()).isEqualTo(series);
        String unrelated=list(c,Map.of("id","mtg-99","title","季度复盘","heldAt","2026-03-20T02:00:00Z","seriesId","series-1"));
        assertThat(job(unrelated).meetings().getFirst().bindingId()).isNull();
        var unbind=remove();
        bindings.remove(tenant,c.id(),once,unbind);
        bindings.remove(tenant,c.id(),once,unbind);
        assertThat(job(repeated).meetings().getFirst().bindingId()).isEqualTo(series);
        bindings.remove(tenant,c.id(),series,remove());
        assertThat(job(repeated).meetings().getFirst().bindingId()).isNull();
        assertThat(queue.panel(tenant).bindings()).isEmpty();
        assertThat(db.queryForList("select details from team_event where tenant_id=? and kind='device'",String.class,tenant)
                .toString()).doesNotContain("季度复盘","mtg-1","Series-1");
    }

    @Test void automaticSeriesNeedsAnExplicitOwnerGrantOnThatCliAndSeries() {
        var c=pair();
        var spare=pair();
        var listing=seriesList(c);
        var id=bindings.bind(tenant,c.id(),bind(listing,"SERIES",project));
        var state=queue.panel(tenant).bindings().getFirst().automation();
        assertThat(state.enabled()).isFalse();
        assertThat(state.version()).isZero();
        assertThat(series.plan(c.auth()).rules()).isEmpty();
        var once=bindings.bind(tenant,c.id(),bind(listing,"OCCURRENCE",project));
        assertThatThrownBy(()->series.edit(tenant,c.id(),once,automate(0,true)))
                .isInstanceOfAny(IllegalArgumentException.class,AccessDeniedException.class,IllegalStateException.class);
        assertThatThrownBy(()->series.edit(tenant,c.id(),id,
                new TeamSeriesAutomation.Edit(uuid(),false,0,true,false,false,7,"提交结果")))
                .isInstanceOf(IllegalArgumentException.class);
        try (var ignored=ActorContext.bind(other)) {
            assertThatThrownBy(()->series.edit(tenant,c.id(),id,automate(0,true))).isInstanceOf(AccessDeniedException.class);
            assertThat(queue.panel(tenant).bindings()).isEmpty();
        }
        series.edit(tenant,c.id(),id,automate(0,true));
        assertThatThrownBy(()->series.edit(tenant,c.id(),id,automate(0,false))).isInstanceOf(IllegalStateException.class);
        var plan=series.plan(c.auth());
        assertThat(plan.rules()).singleElement().satisfies(rule->{
            assertThat(rule.id()).isEqualTo(id);
            assertThat(rule.version()).isOne();
            assertThat(rule.seriesHash()).isEqualTo(hash("SERIES\nSeries-1"));
        });
        assertThat(json.writeValueAsString(plan)).doesNotContain("Series-1","季度复盘",project,other);
        assertThat(series.plan(spare.auth()).rules()).isEmpty();
        assertThatThrownBy(()->series.ready(spare.auth(),finished(id,Instant.now().minusSeconds(120))))
                .isInstanceOfAny(IllegalStateException.class,AccessDeniedException.class,IllegalArgumentException.class);
        devices.revoke(tenant,c.id());
        assertThatThrownBy(()->series.plan(c.auth())).isInstanceOf(SecurityException.class);
    }

    @Test void folderMeetingsCannotBeEnabledForAutomaticImportEvenWithSendCapability() {
        var req=enrol(devices.pairing(tenant,"EXPORT").code());
        var paired=devices.pair(new Enrol(req.code(),req.name(),req.secret(),req.capabilities(),req.targets(),"EXPORT"));
        devices.approve(tenant,paired.deviceId(),paired.fingerprint());
        var c=new Client(paired.deviceId(),"Bearer "+paired.deviceId()+"."+req.secret());
        var id=bindings.bind(tenant,c.id(),bind(seriesList(c),"SERIES",project));
        assertThat(queue.panel(tenant).bindings().getFirst().automation()).isNull();
        assertThatThrownBy(()->series.edit(tenant,c.id(),id,automate(0,true)))
                .isInstanceOfAny(IllegalStateException.class,AccessDeniedException.class,IllegalArgumentException.class);
    }

    @Test void automaticImportRechecksTimeSeriesAndSingleMeetingOverrides() {
        var c=pair();
        var id=enableSeries(c);
        var now=Instant.now();
        var held=now.minusSeconds(120);
        var wrongSeries=new TeamSeriesAutomation.Ready(id,1,"mtg-1","series-1","周期复盘",held,now.minusSeconds(1));
        for (var bad : List.of(wrongSeries,finished(id,now.minusSeconds(7200)),finished(id,now.minusSeconds(1)))) {
            assertThatThrownBy(()->series.ready(c.auth(),bad))
                    .isInstanceOfAny(IllegalArgumentException.class,IllegalStateException.class,AccessDeniedException.class);
        }
        String day=held.atOffset(java.time.ZoneOffset.UTC).toLocalDate().toString();
        String list=queue.submit(tenant,c.id(),new Command(uuid(),true,"LIST",day,null,null,null,null,false,false,null,null,null));
        results.submit(c.auth(),response(queue.claim(c.auth()).job(),Map.of("meetings",List.of(
                Map.of("id","mtg-1","title","周期复盘","heldAt",held.toString(),"seriesId","Series-1")))));
        bindings.bind(tenant,c.id(),bind(list,"OCCURRENCE",newProject("default")));
        series.ready(c.auth(),finished(id,held));
        assertThat(imports()).isEmpty();
        assertThat(queue.claim(c.auth()).job()).isNull();
    }

    @Test void recoverOnlyExplicitSeriesWithFreshScanAndNeverAdvanceOnPartialFailure() {
        var c=pair();
        var id=bindings.bind(tenant,c.id(),bind(seriesList(c),"SERIES",project));
        series.edit(tenant,c.id(),id,new TeamSeriesAutomation.Edit(uuid(),true,0,true,false,false,7,"核对结果",true));
        var zone=java.time.ZoneId.of("Asia/Shanghai");
        var today=java.time.LocalDate.now(zone);
        var held=today.minusDays(29).atTime(10,30).atZone(zone).toInstant();
        db.update("update team_device_binding set auto_since=? where id=?",time(held.minusSeconds(7*86400)),id);
        assertThat(series.plan(c.auth()).dates()).hasSize(3);
        assertThatThrownBy(()->series.ready(c.auth(),finished(id,held))).isInstanceOf(IllegalArgumentException.class);
        var plan=series.plan(c.auth(),true);
        assertThat(plan.historyBindings()).containsExactly(id);
        assertThat(plan.dates()).hasSize(4).endsWith(today.minusDays(29).toString());
        assertThat(queue.panel(tenant).bindings().getFirst().automation().checkedAt()).isNull();
        var other=pair();
        var ack=new TeamSeriesAutomation.Checked(plan.scanId(),true);
        assertThatThrownBy(()->series.checked(other.auth(),ack)).isInstanceOf(IllegalStateException.class);
        series.checked(c.auth(),new TeamSeriesAutomation.Checked(plan.scanId(),false));
        assertThatThrownBy(()->series.checked(c.auth(),ack)).isInstanceOf(IllegalStateException.class);
        var failed=queue.panel(tenant).bindings().getFirst().automation();
        assertThat(failed.checkFailedAt()).isNotNull();
        assertThat(failed.historyThrough()).isNull();
        var retry=series.plan(c.auth(),true);
        assertThat(retry.dates()).isEqualTo(plan.dates());
        assertThatThrownBy(()->series.ready(c.auth(),finished(id,held.plusSeconds(86400)))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->series.ready(c.auth(),finished(id,held.minusSeconds(86400)))).isInstanceOf(IllegalArgumentException.class);
        series.ready(c.auth(),finished(id,held));
        series.ready(c.auth(),finished(id,held));
        var job=queue.claim(c.auth()).job();
        assertThat(job.kind()).isEqualTo("IMPORT");
        results.submit(c.auth(),response(job,Map.of("text","主持人：员工跟进报价复核。")));
        series.checked(c.auth(),new TeamSeriesAutomation.Checked(retry.scanId(),true));
        var latest=queue.panel(tenant).bindings().getFirst().automation();
        assertThat(latest.checkedAt()).isNotNull();
        assertThat(latest.checkFailedAt()).isNull();
        assertThat(latest.historyThrough()).isEqualTo(today.minusDays(29));
        assertThat(latest.assigned()).isZero();
        assertThat(meetings.detail(tenant,latest.meetingId()).status).isEqualTo("DRAFT");
        assertThat(imports()).hasSize(1);
        var next=series.plan(c.auth(),true);
        assertThat(next.dates()).endsWith(today.minusDays(28).toString());
        series.edit(tenant,c.id(),id,automate(1,false));
        assertThatThrownBy(()->series.checked(c.auth(),new TeamSeriesAutomation.Checked(next.scanId(),true)))
                .isInstanceOf(IllegalStateException.class);
        assertThat(series.plan(c.auth(),true).rules()).isEmpty();
    }

    @Test void noHistoricalDatesForOrdinaryGrantsEvenWithNewAgent() {
        var c=pair();
        var id=enableSeries(c);
        db.update("update team_device_binding set auto_since=? where id=?",time(Instant.now().minusSeconds(86400*12)),id);
        var plan=series.plan(c.auth(),true);
        assertThat(plan.dates()).hasSize(3);
        assertThat(plan.historyBindings()).isNull();
        assertThatThrownBy(()->series.ready(c.auth(),finished(id,Instant.now().minusSeconds(86400*6))))
                .isInstanceOf(IllegalArgumentException.class);
        var next=series.plan(c.auth(),true);
        assertThatThrownBy(()->series.checked(c.auth(),new TeamSeriesAutomation.Checked(plan.scanId(),true)))
                .isInstanceOf(IllegalStateException.class);
        series.checked(c.auth(),new TeamSeriesAutomation.Checked(next.scanId(),true));
        assertThat(imports()).isEmpty();
    }

    @Test void automaticMeetingMakesOnePrivateDraftWithMinutesAndSuggestionsAcrossRepeatedReports() {
        var c=pair();
        var id=enableSeries(c);
        var ready=finished(id,Instant.now().minusSeconds(120));
        series.ready(c.auth(),ready);
        series.ready(c.auth(),ready);
        var lease=queue.claim(c.auth()).job();
        assertThat(lease.kind()).isEqualTo("IMPORT");
        assertThat(lease.input()).containsExactlyInAnyOrderEntriesOf(Map.of("meetingId","mtg-1"));
        var receipt=response(lease,Map.of("text","决定：重新核对报价。\n主持人：员工跟进报价复核。"));
        results.submit(c.auth(),receipt);
        results.submit(c.auth(),receipt);
        series.ready(c.auth(),ready);
        assertThat(imports()).singleElement().satisfies(j->assertThat(j.state()).isEqualTo("SUCCEEDED"));
        var state=queue.panel(tenant).bindings().getFirst().automation();
        assertThat(state.lastState()).isEqualTo("DRAFT");
        assertThat(state.assigned()).isZero();
        var meeting=meetings.detail(tenant,state.meetingId());
        assertThat(meeting.status).isEqualTo("DRAFT");
        assertThat(meeting.projectId).isEqualTo(project);
        assertThat(meeting.minutes.decisions()).containsExactly("决定：重新核对报价。");
        assertThat(meeting.items).extracting(TeamIntake.Suggestion::owner).containsExactly(other);
        assertThat(meeting.linkedTasks).isEmpty();
        assertThat(json.writeValueAsString(queue.panel(tenant))).doesNotContain("报价");
        try (var ignored=ActorContext.bind(other)) {
            assertThatThrownBy(()->meetings.detail(tenant,meeting.id)).isInstanceOf(AccessDeniedException.class);
        }
    }

    @Test void recapUsesThePreviousHeldTimeAndCurrentTaskStateForOnlyThisDeviceOwner() {
        var c=pair();
        var id=enableSeries(c);
        var later=Instant.now().minusSeconds(120).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        var earlier=later.minusSeconds(60);
        for (var time:List.of(later,earlier)) {
            series.ready(c.auth(),finished(id,time));
            results.submit(c.auth(),response(queue.claim(c.auth()).job(),Map.of("text","决定：审查。\n主持人：员工跟进报价复核。")));
        }
        var item=series.recap(tenant,c.id(),id,later);
        assertThat(item.heldAt()).isEqualTo(earlier);
        assertThat(item.pending()).isEqualTo(1);
        assertThat(series.recap(tenant,c.id(),id,null).heldAt()).isEqualTo(later);
        assertThat(series.recap(tenant,c.id(),id,earlier).meetingId()).isEmpty();
        var draft=meetings.detail(tenant,item.meetingId());
        meetings.confirm(tenant,draft.id,new TeamMeetings.Confirmation(uuid(),draft.version,draft.minutes,true));
        var task=tasks.create(tenant,new TaskModels.Input("复核合同","私人说明","",project,null,List.of(),other,
                "default",List.of(),"P2",Instant.now().plusSeconds(86400),"提交结果",draft.id,
                draft.items.getFirst().segmentId(),uuid(),true)).task();
        try (var ignored=ActorContext.bind(other)) {
            assertThatThrownBy(()->series.recap(tenant,c.id(),id,later)).isInstanceOf(AccessDeniedException.class);
            var claimed=tasks.act(tenant,task.id,new TaskModels.Command("CLAIM",task.version,uuid(),true,null,
                    null,null,null,null,null,null,null,null,null,null,null)).task();
            tasks.act(tenant,task.id,new TaskModels.Command("PROGRESS",claimed.version,uuid(),true,null,
                    60,"敏感进度说明",null,null,null,null,null,null,null,null,null));
        }
        var result=series.recap(tenant,c.id(),id,later);
        assertThat(result.pending()).isZero();
        assertThat(result.items()).singleElement().satisfies(row -> {
            assertThat(row.id()).isEqualTo(task.id);
            assertThat(row.progress()).isEqualTo(60);
            assertThat(row.status()).isEqualTo("IN_PROGRESS");
        });
        assertThat(json.writeValueAsString(result)).doesNotContain("私人说明","敏感进度说明","报价复核");
        assertThat(series.recap(tenant,c.id(),id,null).items()).isEmpty();
        devices.revoke(tenant,c.id());
        assertThatThrownBy(()->series.recap(tenant,c.id(),id,later)).isInstanceOf(AccessDeniedException.class);
    }

    @Test void historyKeepsBackfillsDistinctAndCollapsesRetriesWithoutExposingSources() {
        var c=pair();
        var id=enableSeries(c);
        var later=Instant.now().minusSeconds(120).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        var earlier=later.minusSeconds(300);
        series.ready(c.auth(),finished(id,later));
        var lease=queue.claim(c.auth()).job();
        results.submit(c.auth(),response(lease,Map.of("text","主持人：员工跟进报价复核。")));
        series.ready(c.auth(),finished(id,earlier));
        var failed=queue.claim(c.auth()).job();
        results.submit(c.auth(),new TeamDeviceResults.Receipt(failed.id(),failed.lease(),"FAILED",json.readTree("{}")));
        var receipt=series.history(tenant,c.id(),id,1);
        assertThat(receipt.more()).isFalse();
        assertThat(receipt.items()).extracting(TeamSeriesAutomation.Result::lastState).containsExactly("DRAFT","FAILED");
        assertThat(receipt.items().getFirst().pending()).isOne();
        assertThat(json.writeValueAsString(receipt)).doesNotContain("报价","mtg-1","Series-1",c.auth());
        db.update("update team_device_job set created_at=? where id=?",time(Instant.now().minusSeconds(200)),failed.id());
        series.ready(c.auth(),finished(id,earlier));
        var retry=series.history(tenant,c.id(),id,1);
        assertThat(retry.items()).hasSize(2);
        assertThat(retry.items().getLast().attempts()).isEqualTo(2);
        assertThat(retry.items().getLast().heldAt()).isEqualTo(earlier);
        assertThat(retry.items().getLast().lastState()).isEqualTo("QUEUED");
        assertThat(series.history(tenant,c.id(),id,2).items()).isEmpty();
        assertThatThrownBy(()->series.history(tenant,c.id(),id,0)).isInstanceOf(IllegalArgumentException.class);
        try(var ignored=ActorContext.bind(other)) {
            assertThatThrownBy(()->series.history(tenant,c.id(),id,1)).isInstanceOf(AccessDeniedException.class);
        }
        devices.revoke(tenant,c.id());
        assertThatThrownBy(()->series.history(tenant,c.id(),id,1)).isInstanceOf(AccessDeniedException.class);
    }

    @Test void cancellingAutomaticImportPreventsTheNextPollFromResubmittingIt() {
        var c=pair();
        var id=enableSeries(c);
        var ready=finished(id,Instant.now().minusSeconds(120));
        series.ready(c.auth(),ready);
        queue.cancel(tenant,imports().getFirst().id());
        series.ready(c.auth(),ready);
        assertThat(imports()).extracting(Job::state).containsExactly("CANCELLED");
        assertThat(queue.claim(c.auth()).job()).isNull();
    }

    @Test void twoComputersCannotDuplicateDraftsButTheNextOccurrenceStillRuns() {
        var first=pair();
        var spare=pair();
        var firstId=enableSeries(first);
        var spareId=enableSeries(spare);
        var now=Instant.now();
        // The provider may reuse a meeting ID for different instances of the same series.
        for (var held : List.of(now.minusSeconds(1800),now.minusSeconds(120))) {
            series.ready(first.auth(),finished(firstId,held));
            series.ready(spare.auth(),finished(spareId,held));
            assertThat(queue.claim(spare.auth()).job()).isNull();
            var lease=queue.claim(first.auth()).job();
            results.submit(first.auth(),response(lease,Map.of("text","议题：工程进度复盘。")));
            series.ready(spare.auth(),finished(spareId,held));
            assertThat(queue.claim(spare.auth()).job()).isNull();
        }
        assertThat(imports()).hasSize(2).extracting(Job::meetingId).doesNotHaveDuplicates();
        assertThat(imports()).extracting(Job::state).containsOnly("SUCCEEDED");
    }

    @Test void pausingOrRemovingAnAutomaticRuleInvalidatesEvenALeasedTranscript() {
        for (boolean pause : List.of(true,false)) {
            var c=pair();
            var id=enableSeries(c);
            var ready=finished(id,Instant.now().minusSeconds(120));
            series.ready(c.auth(),ready);
            var lease=queue.claim(c.auth()).job();
            if (pause) series.edit(tenant,c.id(),id,automate(1,false));
            else bindings.remove(tenant,c.id(),id,remove());
            assertThat(series.plan(c.auth()).rules()).isEmpty();
            var receipt=response(lease,Map.of("text","主持人：员工跟进报价复核。"));
            if ("RUNNING".equals(job(lease.id()).state())) results.submit(c.auth(),receipt);
            else assertThatThrownBy(()->results.submit(c.auth(),receipt)).isInstanceOf(IllegalStateException.class);
            assertThat(job(lease.id()).state()).isEqualTo("CANCELLED");
            assertThatThrownBy(()->series.ready(c.auth(),ready))
                    .isInstanceOfAny(IllegalStateException.class,AccessDeniedException.class,IllegalArgumentException.class);
            assertThat(db.queryForObject("select count(*) from team_meeting where tenant_id=?",Long.class,tenant)).isZero();
        }
    }

    @Test void bindingDoesNotAuthorizeImportAndCannotBeChangedWhileAnImportIsInFlight() {
        var c=pair();
        var first=seriesList(c);
        var series=bindings.bind(tenant,c.id(),bind(first,"SERIES",project));
        var secondProject=newProject("default");
        String later=list(c,Map.of("id","next","title","晚会","heldAt","2026-03-21T02:00:00Z","seriesId","Series-1"));
        assertThat(job(later).meetings().getFirst().bindingId()).isEqualTo(series);
        assertThat(queue.claim(c.auth()).job()).isNull();
        var noConsent=new Command(uuid(),true,"IMPORT",null,later,"next",project,"",false,false,null,null,series);
        assertThatThrownBy(()->queue.submit(tenant,c.id(),noConsent)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->queue.submit(tenant,c.id(),extract(later,"next",true))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->queue.submit(tenant,c.id(),bound(later,"next",secondProject,series)))
                .isInstanceOf(IllegalStateException.class);
        var pending=queue.submit(tenant,c.id(),bound(first,"mtg-1",project,series));
        var once=bindings.bind(tenant,c.id(),bind(first,"OCCURRENCE",secondProject));
        assertThat(queue.claim(c.auth()).job()).isNull();
        assertThat(job(pending).state()).isEqualTo("CANCELLED");
        var running=queue.submit(tenant,c.id(),bound(first,"mtg-1",secondProject,once));
        var lease=queue.claim(c.auth()).job();
        bindings.remove(tenant,c.id(),once,remove());
        results.submit(c.auth(),response(lease,Map.of("text","不能保存")));
        assertThat(job(running).state()).isEqualTo("CANCELLED");
        assertThat(db.queryForObject("select count(*) from team_meeting where tenant_id=?",Long.class,tenant)).isZero();
        var id=queue.submit(tenant,c.id(),bound(later,"next",project,series));
        var approved=queue.claim(c.auth()).job();
        assertThat(approved.input()).containsExactly(entry("meetingId","next"));
        results.submit(c.auth(),response(approved,Map.of("text","请员工下周一发出清单。")));
        var draft=meetings.detail(tenant,job(id).meetingId());
        assertThat(draft.projectId).isEqualTo(project);
        assertThat(draft.status).isEqualTo("DRAFT");
        assertThat(draft.linkedTasks).isEmpty();
    }

    @Test void bindingsRequireFreshOwnedListingAndNeverFollowAnotherGrant() {
        var c=pair();
        var spare=pair();
        var legacy=list(c);
        assertThat(json.valueToTree(job(legacy).meetings().getFirst()).size()).isEqualTo(3);
        assertThatThrownBy(()->bindings.bind(tenant,c.id(),bind(legacy,"SERIES",project))).isInstanceOf(IllegalArgumentException.class);
        var first=seriesList(c);
        var valid=bind(first,"SERIES",project);
        assertThatThrownBy(()->bindings.bind(tenant,spare.id(),valid)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(()->bindings.bind(tenant,c.id(),new TeamDeviceBindings.Bind(uuid(),true,first,
                "outside","OCCURRENCE",project,""))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->bindings.bind(tenant,c.id(),new TeamDeviceBindings.Bind(uuid(),true,first,
                "mtg-1","OCCURRENCE",project,"wrong"))).isInstanceOf(AccessDeniedException.class);
        var id=bindings.bind(tenant,c.id(),valid);
        assertThat(job(seriesList(spare)).meetings().getFirst().bindingId()).isNull();
        assertThatThrownBy(()->bindings.remove(tenant,spare.id(),id,remove())).isInstanceOf(AccessDeniedException.class);
        var secondTenant=org.create(new CreateTenant("外部",uuid(),true)).id();
        assertThat(queue.panel(secondTenant).bindings()).isEmpty();
        assertThatThrownBy(()->bindings.remove(secondTenant,c.id(),id,remove())).isInstanceOf(AccessDeniedException.class);
        try (var ignored=ActorContext.bind(other)) {
            var otherDevice=pair();
            var otherList=seriesList(otherDevice);
            assertThat(queue.panel(tenant).bindings()).isEmpty();
            assertThatThrownBy(()->bindings.remove(tenant,c.id(),id,remove())).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->bindings.bind(tenant,otherDevice.id(),bind(otherList,"SERIES",project)))
                    .isInstanceOf(AccessDeniedException.class);
        }
        db.update("update team_device_job set expires_at=? where id=?",time(Instant.now().minusSeconds(10)),first);
        assertThatThrownBy(()->bindings.bind(tenant,c.id(),bind(first,"OCCURRENCE",project)))
                .isInstanceOf(IllegalStateException.class);
        devices.revoke(tenant,c.id());
        assertThat(queue.panel(tenant).bindings()).isEmpty();
        assertThat(db.queryForList("select id from team_device_binding where device_id=?",c.id())).isEmpty();
    }

    @Test void lostProjectRightsHideTheExceptionWithoutFallingBackToTheSeries() {
        String seriesProject=newProject(other), exceptionProject=newProject(other);
        try (var ignored=ActorContext.bind(other)) {
            var c=pair();
            var list=seriesList(c);
            var series=bindings.bind(tenant,c.id(),bind(list,"SERIES",seriesProject));
            var once=bindings.bind(tenant,c.id(),bind(list,"OCCURRENCE",exceptionProject));
            var id=queue.submit(tenant,c.id(),bound(list,"mtg-1",exceptionProject,once));
            db.update("update team_project set owner='default' where tenant_id=? and id=?",tenant,exceptionProject);
            assertThat(json.writeValueAsString(queue.panel(tenant))).doesNotContain(once,exceptionProject);
            var row=job(list).meetings().getFirst();
            assertThat(row.bindingUnavailable()).isTrue();
            assertThat(row.bindingId()).isNull();
            assertThat(row.seriesBindingId()).isEqualTo(series);
            assertThat(queue.claim(c.auth()).job()).isNull();
            assertThat(job(id).state()).isEqualTo("CANCELLED");
            assertThatThrownBy(()->queue.submit(tenant,c.id(),bound(list,"mtg-1",seriesProject,series)))
                    .isInstanceOf(IllegalStateException.class);
            var replacement=bindings.bind(tenant,c.id(),bind(list,"OCCURRENCE",seriesProject));
            assertThat(job(list).meetings().getFirst().bindingId()).isEqualTo(replacement);
            db.update("update team_project set status='PAUSED' where tenant_id=? and id=?",tenant,seriesProject);
            assertThat(queue.panel(tenant).bindings()).isEmpty();
            assertThat(job(list).meetings().getFirst().bindingUnavailable()).isTrue();
            assertThatThrownBy(()->bindings.bind(tenant,c.id(),bind(list,"SERIES",seriesProject)))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test void optionalSeriesIdMustBeASafeOpaqueIdentifier() {
        var c=pair();
        queue.submit(tenant,c.id(),date());
        var lease=queue.claim(c.auth()).job();
        for (Object bad:Arrays.asList(null,1,"",".",".."," space","a/b","a".repeat(129))) {
            var item=new HashMap<String,Object>(Map.of("id","m","title","周会","heldAt","2026-03-20T02:00:00Z"));
            item.put("seriesId",bad);
            assertThatThrownBy(()->results.submit(c.auth(),response(lease,Map.of("meetings",List.of(item)))))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        assertThat(job(lease.id()).state()).isEqualTo("RUNNING");
    }

    @Test void staleReadLeaseCanBeRecoveredAndLateReplyRejected() {
        var c=pair();
        var id=queue.submit(tenant,c.id(),date());
        var first=queue.claim(c.auth()).job();
        assertThat(queue.claim(c.auth()).job()).isNull();
        loseLease(id);
        var retry=queue.claim(c.auth()).job();
        assertThat(retry.id()).isEqualTo(id);
        assertThat(retry.lease()).isNotEqualTo(first.lease());
        assertThatThrownBy(()->results.submit(c.auth(),response(first,Map.of("meetings",List.of()))))
                .isInstanceOf(IllegalStateException.class);
        results.submit(c.auth(),response(retry,Map.of("meetings",List.of())));
        assertThat(job(id).state()).isEqualTo("SUCCEEDED");
    }

    @Test void ambiguousSendIsNeverReplayedAndAliasIsLocalOnly() {
        var c=pair();
        assertThatThrownBy(()->queue.submit(tenant,c.id(),send("unknown"))).isInstanceOf(AccessDeniedException.class);
        var cmd=send("core");
        String id=queue.submit(tenant,c.id(),cmd);
        assertThat(queue.submit(tenant,c.id(),cmd)).isEqualTo(id);
        assertThat(json.writeValueAsString(queue.panel(tenant))).doesNotContain("仅限内部资料");
        var send=queue.claim(c.auth()).job();
        assertThat(send.input()).containsEntry("target","core").containsEntry("text","仅限内部资料");
        assertThat(db.queryForObject("select payload from team_device_job where id=?",String.class,id)).isEqualTo("{}");
        loseLease(id);
        assertThat(queue.claim(c.auth()).job()).isNull();
        assertThat(job(id).state()).isEqualTo("UNCERTAIN");
        assertThatThrownBy(()->queue.submit(tenant,c.id(),send("core"))).isInstanceOf(IllegalStateException.class);
    }

    @Test void sendOutcomeAndAuditContainNoMessageAndRevokeCutsOffWork() {
        var c=pair();
        String id=queue.submit(tenant,c.id(),send("core"));
        var lease=queue.claim(c.auth()).job();
        var result=response(lease,Map.of("receipt","ref-012"));
        results.submit(c.auth(),result);
        results.submit(c.auth(),result);
        assertThat(job(id).receipt()).isEqualTo("ref-012");
        assertThat(db.queryForList("select details from team_event where tenant_id=?",String.class,tenant)
                .toString()).doesNotContain("仅限内部资料",c.auth());
        String pending=queue.submit(tenant,c.id(),date());
        devices.revoke(tenant,c.id());
        assertThat(job(pending).state()).isEqualTo("CANCELLED");
        assertThatThrownBy(()->queue.claim(c.auth())).isInstanceOf(SecurityException.class);
    }

    @Test void staleProjectVersionOrDisabledAccountCannotDeliverAnImport() {
        var c=pair();
        var id=queue.submit(tenant,c.id(),extract(list(c),"mtg-1",true));
        var lease=queue.claim(c.auth()).job();
        db.update("update team_project set version=version+1 where tenant_id=? and id=?",tenant,project);
        results.submit(c.auth(),response(lease,Map.of("text","不应导入")));
        assertThat(job(id).state()).isEqualTo("CANCELLED");
        assertThat(db.queryForObject("select count(*) from team_meeting where tenant_id=?",Long.class,tenant)).isZero();
        try (var ignored=ActorContext.bind(other)) {
            var b=pair();
            db.update("update user_account set session_version=session_version+1 where username=?",other);
            assertThatThrownBy(()->queue.claim(b.auth())).isInstanceOf(SecurityException.class);
            devices.expire();
            assertThatThrownBy(()->devices.socketId(b.auth())).isInstanceOf(SecurityException.class);
        }
    }

    @Test void unrelatedPrivateDraftDoesNotBlockSecondOwner() {
        var first=pair();
        var firstId=queue.submit(tenant,first.id(),extract(list(first),"mtg-1",true));
        // Promote a separate owner of the same project. The meeting content is still private.
        org.member(tenant,new EditMember(other,"主管","LEADER","","管理",List.of(),"",true,List.of(),1,uuid(),true));
        try (var ignored=ActorContext.bind(other)) {
            var second=pair();
            var id=queue.submit(tenant,second.id(),extract(list(second),"mtg-1",true));
            assertThat(id).isNotEqualTo(firstId);
            assertThat(queue.panel(tenant).jobs()).extracting(Job::id).doesNotContain(firstId);
        }
    }

    @Test void approvedPackageBytesArePinnedAndIndependentOfChangesOnDisk(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path temp) throws Exception {
        var name="databuddy-local-agent-windows-amd64.zip";
        var bundle=java.nio.file.Files.writeString(temp.resolve(name),"original");
        var manifest=hash("original")+"  "+name+"\n";
        java.nio.file.Files.writeString(temp.resolve("SHA256SUMS"),manifest);
        var server=new TeamDevicePackages(devices,temp.toString(),hash(manifest));
        java.nio.file.Files.writeString(bundle,"changed after startup");
        assertThat(server.download(tenant,"windows-amd64").getBody())
                .isEqualTo("original".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertThat(server.download(tenant,"../../etc").getStatusCode().value()).isEqualTo(404);
        assertThatThrownBy(()->server.packages("other")).isInstanceOf(AccessDeniedException.class);
        assertThatThrownBy(()->new TeamDevicePackages(devices,temp.toString(),hash(manifest)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(()->new TeamDevicePackages(devices,temp.toString(),hash("unapproved")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void onlyWindowsX64InstallersAreStreamedFromAPinnedSnapshot(@org.junit.jupiter.api.io.TempDir java.nio.file.Path temp) throws Exception {
        String file="databuddy-local-agent-windows-amd64.exe";
        var source=java.nio.file.Files.writeString(temp.resolve(file),"MZapproved");
        String lite="databuddy-local-agent-windows-amd64-lite.exe";
        java.nio.file.Files.writeString(temp.resolve(lite),"MZlite");
        String manifest=hash("MZapproved")+"  "+file+"\n";
        String retired=hash("MZlite")+"  "+lite+"\n"+manifest;
        var sums=java.nio.file.Files.writeString(temp.resolve("SHA256SUMS"),retired);
        assertThatThrownBy(()->new TeamDevicePackages(devices,temp.toString(),hash(retired)))
                .isInstanceOf(IllegalArgumentException.class);
        java.nio.file.Files.writeString(sums,manifest);
        var server=new TeamDevicePackages(devices,temp.toString(),hash(manifest));
        try {
            assertThat(server.packages(tenant).get("items")).extracting(TeamDevicePackages.Item::target)
                    .containsExactly("windows-amd64");
            assertThat(server.download(tenant,"windows-amd64-lite").getStatusCode().value()).isEqualTo(404);
            assertThat(server.update("windows-amd64-lite",null,false).getStatusCode().value()).isEqualTo(400);
            java.nio.file.Files.writeString(source,"MZchanged");
            var response=server.download(tenant,"windows-amd64");
            assertThat(response.getHeaders().getContentDisposition().getFilename()).isEqualTo(file);
            var snapshot=(org.springframework.core.io.FileSystemResource)response.getBody();
            assertThat(java.nio.file.Files.readString(snapshot.getFile().toPath())).isEqualTo("MZapproved");
            assertThatThrownBy(()->server.download("other","windows-amd64")).isInstanceOf(AccessDeniedException.class);
            assertThatThrownBy(()->new TeamDevicePackages(devices,temp.toString(),hash(manifest)))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThat(server.update("windows-amd64",null,false).getBody())
                    .isEqualTo(Map.of("sha256",hash("MZapproved"),"size",10L,"approved",false));
            assertThat(server.update("windows-amd64",hash("MZlite"),true).getStatusCode().value()).isEqualTo(409);
            assertThat(server.update("windows-amd64",hash("MZapproved"),true).getBody()).isSameAs(snapshot);
            assertThat(server.update("../windows-amd64",null,false).getStatusCode().value()).isEqualTo(400);
            server.cleanup();
            assertThat(snapshot.exists()).isFalse();
            String wrong=manifest.replace("windows","linux");
            java.nio.file.Files.writeString(sums,wrong);
            assertThatThrownBy(()->new TeamDevicePackages(devices,temp.toString(),hash(wrong)))
                    .isInstanceOf(IllegalArgumentException.class);
        } finally {server.cleanup();}
    }

    @Test void changedMemberAndMissingMeetingRoleAreEnforcedAtEveryStep() {
        try (var ignored=ActorContext.bind(other)) {
            var c=pair();
            String list=list(c);
            assertThatThrownBy(()->queue.submit(tenant,c.id(),extract(list,"mtg-1",true))).isInstanceOf(AccessDeniedException.class);
            db.update("update team_member set version=version+1 where tenant_id=? and username=?",tenant,other);
            assertThatThrownBy(()->queue.claim(c.auth())).isInstanceOf(SecurityException.class);
            assertThat(queue.panel(tenant).jobs()).isEmpty();
        }
    }
}
