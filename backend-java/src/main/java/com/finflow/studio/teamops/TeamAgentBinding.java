package com.finflow.studio.teamops;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static com.finflow.studio.teamops.TeamDevices.*;
import static com.finflow.studio.teamops.TeamDirectory.blank;

/** Only the server resolves a choice. The confirmation endpoint loads its snapshot from private storage. */
@Service
class TeamAgentBinding {
    static final int DEFAULT_DAYS=7;
    static final String DEFAULT_CRITERIA="反馈跟进结果，提交交付物或说明处理结论";

    record Choice(String action,String deviceId,String projectId,String unitId,String listJobId,String meetingId,
                  String scope,String bindingId,boolean allowModel,boolean autoAssign,int days,String criteria,
                  boolean recover) {
        Choice {
            unitId=blank(unitId);
            listJobId=blank(listJobId);
            meetingId=blank(meetingId);
            bindingId=blank(bindingId);
            criteria=blank(criteria);
            if ("BIND_ENABLE".equals(action) || ("ENABLE".equals(action) && autoAssign)) {
                if (days==0) days=DEFAULT_DAYS;
                if (criteria.isEmpty()) criteria=DEFAULT_CRITERIA;
            }
        }
        boolean creates() { return "BIND".equals(action) || "BIND_ENABLE".equals(action); }
        boolean enables() { return "ENABLE".equals(action) || "BIND_ENABLE".equals(action); }
    }
    record Snapshot(Choice choice,String fingerprint) {}
    private record Member(String username,int version,boolean enabled) {}
    private record Existing(String source,String title,Instant heldAt,int version,boolean enabled,
                            boolean allowModel,boolean autoAssign,int days,String criteria,boolean recover) {}
    private record State(Choice choice,Owner owner,String device,Grants grants,Instant expiresAt,int projectVersion,
                         List<Member> members,List<String> eligible,TeamDeviceQueue.Item item,Existing existing) {}
    private record Checked(Snapshot snapshot,int version) {}

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final TeamDirectory directory;
    private final TeamDevices devices;
    private final TeamDeviceBindings bindings;
    private final TeamSeriesAutomation automation;
    private final TeamSeriesProof proof;

    TeamAgentBinding(JdbcTemplate db,ObjectMapper json,TeamDirectory directory,TeamDevices devices,
                     TeamDeviceBindings bindings,TeamSeriesAutomation automation,TeamSeriesProof proof) {
        this.db=db;
        this.json=json;
        this.directory=directory;
        this.devices=devices;
        this.bindings=bindings;
        this.automation=automation;
        this.proof=proof;
    }

    @Transactional
    public Snapshot snapshot(String tenant,Choice choice) {
        return verify(tenant,choice).snapshot();
    }

    private void validate(Choice c) {
        check(c!=null && c.action()!=null && Set.of("BIND","BIND_ENABLE","ENABLE","PAUSE","UNBIND").contains(c.action())
                && !blank(c.deviceId()).isEmpty() && !blank(c.projectId()).isEmpty(),"请选择设备、项目和操作");
        check(c.creates() ? !c.listJobId().isEmpty() && !c.meetingId().isEmpty() && c.bindingId().isEmpty()
                : c.listJobId().isEmpty() && c.meetingId().isEmpty() && !c.bindingId().isEmpty(),"请重新选择会议或已有绑定");
        check("SERIES".equals(c.scope()) || ("OCCURRENCE".equals(c.scope())
                && ("BIND".equals(c.action()) || "UNBIND".equals(c.action()))),"仅周期会议可以开启或暂停自动纪要");
        check(c.enables() || !(c.allowModel() || c.autoAssign() || c.recover()),"请单独确认自动纪要授权");
        check(!c.autoAssign() || proof.enabled(),"管理员尚未配置企业会议签名公钥，可先开启自动纪要");
        check(!c.enables() || (c.days()>=0 && c.days()<=30 && c.criteria().length()<=240
                && c.criteria().indexOf(0)<0),"请核对默认期限（1 至 30 天）与验收标准（最多 240 字）");
    }

    private Checked verify(String tenant,Choice c) {
        validate(c);
        // Same order as manual binding, grant changes and revocation. Hold through both domain writes.
        if (db.queryForList("select id from team_tenant where id=? for update",tenant).isEmpty())
            throw TeamDirectory.denied();
        var owner=devices.owner(tenant);
        var device=devices.owned(owner,c.deviceId());
        if (!device.active() || !"CLI".equals(device.meetingSource())
                || !device.allowed().containsAll(List.of("LIST","IMPORT"))) throw TeamDirectory.denied();
        if (db.queryForList("select username from user_account where username=? and enabled=true and session_version=? for update",
                owner.actor(),owner.session()).isEmpty()) throw TeamDirectory.denied();
        var scope=directory.scope(tenant);
        scope.requireManage(c.unitId(),c.projectId());
        int projectVersion=bindings.projectVersion(tenant,c.projectId());
        if (projectVersion<1) throw new IllegalStateException("项目未启用，请重新选择");
        var members=db.query("""
                select m.username,m.version,m.enabled,a.enabled from team_project_member p
                join team_member m on m.tenant_id=p.tenant_id and m.username=p.username
                join user_account a on a.username=m.username
                where p.tenant_id=? and p.project_id=? order by m.username
                """,(r,i)->new Member(r.getString(1),r.getInt(2),r.getBoolean(3) && r.getBoolean(4)),tenant,c.projectId());
        var eligible=directory.eligibleMembers(tenant,c.unitId(),c.projectId()).stream().sorted().toList();
        TeamDeviceQueue.Item item=null;
        Existing existing=null;
        if (c.creates()) {
            item=bindings.selected(device,c.listJobId(),c.meetingId());
            check(!"SERIES".equals(c.scope()) || item.seriesId()!=null,"该会议没有周期编号，仅能绑定本场");
            // Include hidden bindings and occurrence overrides. The agent must never replace either.
            if (!bindings.index(owner,scope,device.id(),item).entries().isEmpty())
                throw new IllegalStateException("本场或该周期已有项目绑定，请先核对并解除原绑定");
        } else {
            existing=existing(tenant,c);
            if ("PAUSE".equals(c.action()) && !existing.enabled())
                throw new IllegalStateException("自动纪要已暂停，请刷新后重新选择");
        }
        var state=new State(c,owner,device.fingerprint(),device.grants(),device.expiresAt(),projectVersion,
                members,eligible,item,existing);
        return new Checked(new Snapshot(c,hash(json.writeValueAsString(state))),existing==null ? 0 : existing.version());
    }

    // A routine scan or job receipt must not invalidate the preview. Pin the binding and consent only.
    private Existing existing(String tenant,Choice c) {
        return db.query("""
                select source_hash,title,held_at,auto_version,auto_enabled,auto_model,auto_assign,auto_days,
                       auto_criteria,auto_recover from team_device_binding
                where tenant_id=? and device_id=? and id=? and binding_scope=? and project_id=? and unit_id=?
                for update
                """,(r,i)->new Existing(r.getString(1),r.getString(2),r.getTimestamp(3).toInstant(),r.getInt(4),
                r.getBoolean(5),r.getBoolean(6),r.getBoolean(7),r.getInt(8),r.getString(9),r.getBoolean(10)),
                tenant,c.deviceId(),c.bindingId(),c.scope(),c.projectId(),c.unitId())
                .stream().findFirst().orElseThrow(TeamDirectory::denied);
    }

    @Transactional
    public String execute(String tenant,Snapshot confirmed) {
        var c=confirmed.choice();
        var current=verify(tenant,c);
        if (!current.snapshot().equals(confirmed))
            throw new IllegalStateException("设备授权、项目成员、会议或绑定已变更，请重新预览确认");
        String id=c.bindingId();
        if (c.creates()) {
            id=bindings.bind(tenant,c.deviceId(),new TeamDeviceBindings.Bind(uuid(),true,c.listJobId(),
                    c.meetingId(),c.scope(),c.projectId(),c.unitId()));
        }
        if ("UNBIND".equals(c.action())) {
            bindings.remove(tenant,c.deviceId(),id,new TeamDeviceBindings.Remove(uuid(),true));
        } else if (c.enables() || "PAUSE".equals(c.action())) {
            automation.edit(tenant,c.deviceId(),id,new TeamSeriesAutomation.Edit(uuid(),true,current.version(),
                    c.enables(),c.allowModel(),c.autoAssign(),c.days(),c.criteria(),c.recover()));
        }
        return id;
    }
}
