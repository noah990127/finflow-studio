package com.finflow.studio.assistant;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.ActorContext;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/** One private AI member per definition. Combining members for a run grants no additional permissions. */
@Service
public class AgentCrewCatalog {
    public record Role(String name, String instructions) {}
    public record Crew(String id, String name, int version, List<Role> roles) {}

    private static final int LIMIT = 50;
    private final JdbcClient jdbc;
    private final JsonMapper json;

    public AgentCrewCatalog(JdbcClient jdbc, JsonMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    private String owner(boolean lock) {
        if (!ActorContext.isBound()) throw new SecurityException("请先登录");
        // Serialize writes for one owner, including two concurrent attempts to claim the last slot.
        return jdbc.sql("select username from user_account where username=? and enabled=true" + (lock ? " for update" : ""))
                .param(ActorContext.current()).query(String.class).optional()
                .orElseThrow(() -> new AccessDeniedException("账号不可用"));
    }

    private Crew map(ResultSet row, int index) throws SQLException {
        return new Crew(row.getString("id"), row.getString("name"), row.getInt("version"),
                List.of(json.readValue(row.getString("roles_json"), Role[].class)));
    }

    @Transactional(readOnly = true)
    public List<Crew> list() {
        return jdbc.sql("""
                select id, name, version, roles_json from assistant_crew
                where owner_id=? order by updated_at desc, id
                """).param(owner(false)).query(this::map).list();
    }

    /** Resolve a reviewed snapshot. A foreign id and a stale id must be indistinguishable. */
    @Transactional(readOnly = true)
    public Crew require(String id, int version) {
        String actor = owner(false);
        checkKey(id, version);
        return jdbc.sql("""
                select id, name, version, roles_json from assistant_crew
                where owner_id=? and id=? and version=?
                """).params(actor, id, version).query(this::map).optional().orElseThrow(AgentCrewCatalog::changed);
    }

    @Transactional
    public Crew save(Crew input) {
        String actor = owner(true);
        boolean create = input.id() == null || input.id().isEmpty();
        if (create && input.version() != 0) throw new IllegalArgumentException("新建 AI 成员的版本必须为 0");
        if (!create) checkKey(input.id(), input.version());
        String id = create ? UUID.randomUUID().toString() : input.id();
        String name = field(input.name(), 32, "成员名称", false);
        String key = name.toLowerCase(Locale.ROOT);
        List<Role> roles = validateMember(name, input.roles());
        String encoded = json.writeValueAsString(roles);
        try {
            if (create) {
                if (jdbc.sql("select count(*) from assistant_crew where owner_id=?")
                        .param(actor).query(Integer.class).single() >= LIMIT)
                    throw new IllegalStateException("最多保存 " + LIMIT + " 个 AI 成员，请先删除不再使用的成员");
                jdbc.sql("""
                        insert into assistant_crew(id,owner_id,name,name_key,roles_json,version,updated_at)
                        values(?,?,?,?,?,1,current_timestamp)
                        """).params(id, actor, name, key, encoded).update();
            } else {
                int count = jdbc.sql("""
                        update assistant_crew set name=?,name_key=?,roles_json=?,version=version+1,updated_at=current_timestamp
                        where owner_id=? and id=? and version=?
                        """).params(name, key, encoded, actor, id, input.version()).update();
                if (count != 1) throw changed();
            }
        } catch (DuplicateKeyException duplicate) {
            throw new IllegalStateException("已保存同名 AI 成员，请换个名称");
        }
        return new Crew(id, name, input.version() + 1, roles);
    }

    @Transactional
    public void delete(String id, int version) {
        String actor = owner(true);
        checkKey(id, version);
        if (jdbc.sql("delete from assistant_crew where owner_id=? and id=? and version=?")
                .params(actor, id, version).update() != 1) throw changed();
    }

    private static IllegalStateException changed() {
        return new IllegalStateException("AI 成员已更新或不可用，请刷新后重新核对");
    }

    private static void checkKey(String id, int version) {
        if (id == null || id.isBlank() || id.length() > 64 || id.indexOf('\0') >= 0 || version <= 0)
            throw new IllegalArgumentException("请提供有效的 AI 成员和版本");
    }

    private static List<Role> validateMember(String name, List<Role> roles) {
        if (roles == null || roles.size() != 1 || roles.getFirst() == null)
            throw new IllegalArgumentException("请每次保存一名 AI 成员");
        Role member = roles.getFirst();
        if (!name.equals(field(member.name(), 32, "成员名称", false)))
            throw new IllegalArgumentException("成员名称不一致，请重新核对");
        return List.of(new Role(name, field(member.instructions(), 1200, "成员职责", true)));
    }

    // Match browser trim(), including non-breaking spaces and the BOM from pasted text.
    private static boolean space(char c) {
        return c == '\uFEFF' || Character.isSpaceChar(c) || (c >= '\t' && c <= '\r');
    }

    private static String field(String raw, int max, String label, boolean multiline) {
        int start = 0, end = raw == null ? 0 : raw.length();
        while (start < end && space(raw.charAt(start))) start++;
        while (end > start && space(raw.charAt(end-1))) end--;
        if (start == end || end - start > max)
            throw new IllegalArgumentException(label + "请填写 1 至 " + max + " 个字符");
        String value = raw.substring(start, end);
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(value)
                || value.chars().anyMatch(c -> Character.isISOControl(c) && !(multiline && (c == '\n' || c == '\r' || c == '\t'))))
            throw new IllegalArgumentException(label + "含有无效字符");
        return value;
    }
}
