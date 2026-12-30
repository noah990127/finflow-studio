package com.finflow.studio.teamops;

import com.finflow.studio.auth.AccessDeniedException;
import com.finflow.studio.auth.OidcAccounts;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Deployment-owned connector credentials and mappings. Callers must also check live TeamDirectory access. */
@Service
public class EnterprisePolicy {
    private static final Set<String> PROVIDERS = Set.of("welink", "wetask", "outlook");
    private static final Pattern TOKEN = Pattern.compile("[a-zA-Z0-9._~+/-]{32,512}=*");
    private static final Pattern ADDRESS = Pattern.compile("(?=.{1,64}@)[A-Za-z0-9_%+-]+(?:\\.[A-Za-z0-9_%+-]+)*@"
            + "(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?\\.)+[A-Za-z]{2,63}");
    private static final byte[] DISABLED = new byte[32];

    private record Tenant(Map<String, byte[]> digests, Map<String, String> usernames,
                          Map<String, String> employees, Map<String, String> emails, Map<String, String> projects,
                          Map<String, String> wetaskProjects, boolean chatEnabled, boolean wetaskWorkspace,
                          boolean teamFiles, String taskBaseUrl, boolean outlookMinutesAttachment) {}
    private final Map<String, Tenant> tenants;
    private final Set<String> siteWeTaskTeams;
    private final java.util.function.Predicate<String> employeeAllowed;
    private final OidcAccounts directory;

    @Autowired
    public EnterprisePolicy(@Value("${finflow.teamops.connectors:}") String path, ObjectMapper json, OidcAccounts accounts) {
        this.directory=accounts;
        this.employeeAllowed=accounts==null ? name -> true : accounts::allowsEmployee;
        if (path == null || path.isBlank()) {
            tenants = Map.of();
            siteWeTaskTeams=Set.of();
            return;
        }
        try (var input = Files.newInputStream(Path.of(path))) {
            var root = json.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY,
                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(input);
            checkFields(root, Set.of("tenants","personalWeTask"));
            var configured = new HashMap<String, Tenant>();
            var tokens = new HashSet<String>();
            for (var entry : root.required("tenants").asObject().properties()) {
                if (TeamDevices.personal(entry.getKey())) throw new IllegalArgumentException();
                configured.put(identifier(entry.getKey(), 64), readTenant(entry.getValue(), tokens));
            }
            // A distinct service credential can only read personal identity and to-dos.
            // It is never an organization, a membership, or a delivery principal.
            var shared=new HashSet<String>();
            if (root.has("personalWeTask")) {
                var personal=root.required("personalWeTask");
                checkFields(personal,Set.of("wetaskToken","people","wetaskTaskBaseUrl","sharedTenants"));
                if (personal.has("sharedTenants")) {
                    for (var row:personal.get("sharedTenants").asArray()) {
                        String id=identifier(row.stringValue(),64);
                        if (!shared.add(id) || !configured.containsKey(id) || !configured.get(id).digests.containsKey("wetask"))
                            throw new IllegalArgumentException();
                    }
                    personal.asObject().remove("sharedTenants");
                }
                personal.asObject().put("wetaskWorkspace",true);
                configured.put(TeamDevices.PERSONAL, readTenant(personal,tokens));
            }
            siteWeTaskTeams=Set.copyOf(shared);
            tenants = Map.copyOf(configured);
        } catch (Exception invalid) {
            // Jackson and filesystem diagnostics can contain credentials, addresses or secret paths.
            throw new IllegalStateException("TeamOps 企业连接配置无效，请检查文件权限、令牌和人员项目映射");
        }
    }

    EnterprisePolicy(String path, ObjectMapper json) { this(path,json,null); }

    private static Tenant readTenant(JsonNode node, Set<String> tokens) {
        checkFields(node, Set.of("welinkToken", "wetaskToken", "outlookToken", "people", "projects",
                "wetaskProjects", "chatEnabled", "wetaskWorkspace", "wetaskTeamFiles", "wetaskTaskBaseUrl",
                "outlookMinutesAttachment"));
        var digests = new HashMap<String, byte[]>();
        for (String provider : PROVIDERS) {
            var field = node.get(provider + "Token");
            if (field == null) continue;
            String token = field.stringValue();
            if (token == null || token.length() > 512 || !TOKEN.matcher(token).matches() || !tokens.add(token)) {
                throw new IllegalArgumentException();
            }
            digests.put(provider, digest(token));
        }

        var usernames = new HashMap<String, String>();
        var employees = new HashMap<String, String>();
        var emails = new HashMap<String, String>();
        var addresses = new HashSet<String>();
        if (node.has("people")) {
            for (var entry : node.get("people").asObject().properties()) {
                String user = identifier(entry.getKey(), 64);
                var person = entry.getValue();
                checkFields(person, Set.of("employeeId", "email"));
                String employee = identifier(person.required("employeeId").stringValue(), 256);
                if (usernames.putIfAbsent(employee, user) != null) throw new IllegalArgumentException();
                employees.put(user, employee);
                if (person.has("email") || digests.containsKey("outlook")) {
                    String address = person.required("email").stringValue();
                    if (address == null || address.length() > 254 || !ADDRESS.matcher(address).matches()
                            || !addresses.add(address.toLowerCase(Locale.ROOT))) throw new IllegalArgumentException();
                    emails.put(user, address);
                }
            }
        }

        var projects = new HashMap<String, String>();
        var keys = new HashSet<String>();
        if (node.has("projects")) {
            for (var entry : node.get("projects").asObject().properties()) {
                String key = identifier(entry.getValue().stringValue(), 256);
                if (!keys.add(key)) throw new IllegalArgumentException();
                projects.put(identifier(entry.getKey(), 64), key);
            }
        }
        // Only explicitly delegated targets may be listed. A fixed project reserves its key.
        var wetaskProjects = new HashMap<String, String>();
        if (node.has("wetaskProjects")) {
            for (var entry : node.get("wetaskProjects").asObject().properties()) {
                String key = identifier(entry.getKey(), 256);
                String name = entry.getValue().stringValue();
                if (!keys.add(key) || name == null || name.isBlank() || name.length() > 160
                        || name.codePoints().anyMatch(Character::isISOControl)) throw new IllegalArgumentException();
                wetaskProjects.put(key, name.strip());
            }
        }
        if (node.has("chatEnabled") && !node.get("chatEnabled").isBoolean()) throw new IllegalArgumentException();
        boolean chat = node.has("chatEnabled") && node.get("chatEnabled").booleanValue();
        if (chat && !digests.containsKey("welink")) throw new IllegalArgumentException();
        if (node.has("wetaskWorkspace") && !node.get("wetaskWorkspace").isBoolean()) throw new IllegalArgumentException();
        boolean workspace = node.has("wetaskWorkspace") && node.get("wetaskWorkspace").booleanValue();
        if (node.has("wetaskTeamFiles") && !node.get("wetaskTeamFiles").isBoolean()) throw new IllegalArgumentException();
        boolean files = node.has("wetaskTeamFiles") && node.get("wetaskTeamFiles").booleanValue();
        if (files && !workspace) throw new IllegalArgumentException();
        if (workspace && !digests.containsKey("wetask")) throw new IllegalArgumentException();
        if (node.has("outlookMinutesAttachment") && !node.get("outlookMinutesAttachment").isBoolean())
            throw new IllegalArgumentException();
        boolean attachment = node.has("outlookMinutesAttachment") && node.get("outlookMinutesAttachment").booleanValue();
        if (attachment && !digests.containsKey("outlook")) throw new IllegalArgumentException();
        String taskBaseUrl="";
        if (node.has("wetaskTaskBaseUrl")) {
            taskBaseUrl=node.get("wetaskTaskBaseUrl").stringValue();
            if (!workspace || taskBaseUrl==null || taskBaseUrl.length()>512) throw new IllegalArgumentException();
            var endpoint=java.net.URI.create(taskBaseUrl);
            if (!"https".equals(endpoint.getScheme()) || endpoint.getHost()==null || endpoint.getPort()==0
                    || endpoint.getPort()>65535 || endpoint.getUserInfo()!=null || endpoint.getRawQuery()!=null
                    || endpoint.getRawFragment()!=null || !endpoint.getRawPath().matches("[A-Za-z0-9_./~-]*")
                    || !endpoint.normalize().equals(endpoint)) throw new IllegalArgumentException();
            if (!taskBaseUrl.endsWith("/")) taskBaseUrl+="/";
        }
        return new Tenant(Map.copyOf(digests), Map.copyOf(usernames), Map.copyOf(employees),
                Map.copyOf(emails), Map.copyOf(projects), Map.copyOf(wetaskProjects), chat, workspace, files, taskBaseUrl, attachment);
    }

    private static void checkFields(JsonNode node, Set<String> fields) {
        if (!node.isObject() || !fields.containsAll(node.propertyNames())) throw new IllegalArgumentException();
    }

    private static String identifier(String value, int maxLength) {
        if (value == null || value.isEmpty() || value.length() > maxLength || value.codePoints().anyMatch(c ->
                Character.isWhitespace(c) || Character.isSpaceChar(c) || Character.isISOControl(c))) {
            throw new IllegalArgumentException();
        }
        return value;
    }

    private static byte[] digest(String token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private byte[] expectedDigest(String tenant, String provider) {
        var policy = tenant == null ? null : tenants.get(tenant);
        return policy == null || provider == null ? DISABLED : policy.digests.getOrDefault(provider, DISABLED);
    }

    public boolean enabled(String tenant, String provider) {
        return expectedDigest(tenant, provider) != DISABLED;
    }

    boolean minutesAttachment(String tenant) {
        return enabled(tenant,"outlook") && tenants.get(tenant).outlookMinutesAttachment();
    }

    public boolean teamFiles(String tenant) {
        return workspace(tenant) && tenants.get(tenant).teamFiles();
    }

    public boolean workspace(String tenant) {
        return enabled(tenant,"wetask") && tenants.get(tenant).wetaskWorkspace();
    }

    // Only the operator can set the upstream host. Never use a link supplied by a connector or task title.
    String taskUrl(String tenant,String id) {
        String base=requireTenant(tenant).taskBaseUrl();
        if (base.isEmpty() || ".".equals(id) || "..".equals(id)) return "";
        return base+java.net.URLEncoder.encode(id,StandardCharsets.UTF_8);
    }

    boolean reserved(String tenant, String key) {
        return requireTenant(tenant).projects.containsValue(key);
    }

    public boolean chatEnabled(String tenant) {
        return enabled(tenant,"welink") && tenants.get(tenant).chatEnabled();
    }

    public void authorize(String tenant, String provider, String authorizationHeader) {
        if (TeamDevices.personal(tenant)) throw denied();
        authenticate(tenant,provider,authorizationHeader);
    }

    void authorizeWeTaskRead(String tenant,String authorizationHeader) {
        authenticate(tenant,"wetask",authorizationHeader);
    }

    private void authenticate(String tenant,String provider,String authorizationHeader) {
        byte[] expected = expectedDigest(tenant, provider);
        String token = authorizationHeader != null && authorizationHeader.regionMatches(true, 0, "Bearer ", 0, 7)
                ? authorizationHeader.substring(7) : "";
        if (!MessageDigest.isEqual(expected, digest(token)) || expected == DISABLED) throw denied();
    }

    // Resolve the organization-specific mapping or a site-wide employee number. Never guess a username.
    OidcAccounts.Employee resolveEmployee(String tenant,String id,OidcAccounts directory) {
        var account=directory.employee(id);
        var mapping=tenants.get(tenant);
        String mapped=mapping==null ? null : mapping.usernames.get(id);
        var username=account==null ? mapped : account.username();
        if (username==null || "default".equalsIgnoreCase(username) || !employeeAllowed.test(username)
                || (mapped!=null && !mapped.equals(username))
                || (mapping!=null && !id.equals(mapping.employees.getOrDefault(username,id)))
                || (directory.assignedNumber(username)!=null && !id.equals(directory.assignedNumber(username))))
            throw new IllegalArgumentException("工号未开通、身份不一致或不在可用范围，请核对企业名册");
        return account!=null ? account : new OidcAccounts.Employee(username,username);
    }

    public String username(String tenant, String employeeId) {
        var username=lookup(requireTenant(tenant).usernames, employeeId);
        if (!employeeAllowed.test(username)) throw denied();
        return username;
    }

    public String employeeId(String tenant, String username) {
        if (username==null || !employeeAllowed.test(username)) throw denied();
        var mapping=requireTenant(tenant);
        if (TeamDevices.personal(tenant)) {
            if ("default".equalsIgnoreCase(username)) throw denied();
            String explicit=mapping.employees.get(username);
            String assigned=directory==null?null:directory.assignedNumber(username);
            String id=assigned==null?explicit:assigned;
            if (id==null || explicit!=null && !explicit.equals(id)
                    || !username.equals(mapping.usernames.getOrDefault(id,username))) throw denied();
            var authoritative=directory==null?null:directory.employee(id);
            if (authoritative!=null && !username.equals(authoritative.username())) throw denied();
            return id;
        }
        return lookup(mapping.employees, username);
    }

    // Org membership, project access and action grants are always checked by
    // the caller. Only approved WeTask connectors may inherit the site directory.
    boolean sharesWeTask(String tenant) {
        return siteWeTaskTeams.contains(tenant);
    }

    String weTaskEmployee(String tenant,String actor) {
        if (!sharesWeTask(tenant)) return employeeId(tenant,actor);
        var site=employeeId(TeamDevices.PERSONAL,actor);
        var mapping=requireTenant(tenant);
        if (!site.equals(mapping.employees.getOrDefault(actor,site))
                || !actor.equals(mapping.usernames.getOrDefault(site,actor))) throw denied();
        return site;
    }

    public String email(String tenant, String username) {
        if (username==null || !employeeAllowed.test(username)) throw denied();
        return lookup(requireTenant(tenant).emails, username);
    }

    public String projectKey(String tenant, String projectId) {
        return lookup(requireTenant(tenant).projects, projectId);
    }

    boolean fixedProject(String tenant, String projectId) {
        return requireTenant(tenant).projects.containsKey(projectId);
    }

    Map<String, String> wetaskProjects(String tenant) {
        return requireTenant(tenant).wetaskProjects;
    }

    private Tenant requireTenant(String tenant) {
        Tenant policy = tenant == null ? null : tenants.get(tenant);
        if (policy == null) throw denied();
        return policy;
    }

    private static String lookup(Map<String, String> approved, String key) {
        String value = key == null ? null : approved.get(key);
        if (value == null) throw denied();
        return value;
    }

    private static AccessDeniedException denied() {
        return new AccessDeniedException("企业连接未获授权");
    }
}
