package com.finflow.studio.teamops;

import com.finflow.studio.assistant.CrewPlan;
import com.finflow.studio.assistant.CrewWebSteps;
import com.finflow.studio.assistant.WebObjective;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.stereotype.Service;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.util.*;
import java.util.function.Consumer;

import static com.finflow.studio.teamops.TeamDirectory.denied;

/** Single-run browser authority is never imported from a message, a model response or a prior run. */
@Service
public class CrewDesktop {
    /** Safe for an execution record. Never copy provider errors, site content or field values. */
    public static final class StepFailure extends IllegalStateException {
        StepFailure(int index, int count, CrewWebSteps.Step step) {
            super("本机网页第 "+(index+1)+"/"+count+" 步未完成。"+switch (step.action()) {
                case "upload" -> "请核对文件类型、大小和本机授权。";
                case "download" -> "请核对下载按钮、文件类型和大小。";
                case "submit" -> "请核对本机确认框和网站回执。";
                case "wait","read","scroll" -> "请核对本机页面是否已加载并登录。";
                default -> "请核对本机页面和控件名称，确保只匹配一个控件。";
            }+"如已上传或提交，请先查原网站。不会自动重放。");
        }
    }

    public static final class GoalFailure extends IllegalStateException {
        GoalFailure(BrowserJourney.Stop stopped) { super(stopped.getMessage()); }
    }

    private final TeamDirectory directory;
    private final WeTaskBrowserReader browser;
    private final WeTaskResearch privacy;

    private final CrewMemory memory;

    CrewDesktop(TeamDirectory directory,WeTaskBrowserReader browser,WeTaskResearch privacy) {
        this(directory,browser,privacy,null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    CrewDesktop(TeamDirectory directory,WeTaskBrowserReader browser,WeTaskResearch privacy,CrewMemory memory) {
        this.memory=memory;
        this.directory=directory;
        this.browser=browser;
        this.privacy=privacy;
    }

    public record Consent(String tenantId,String url,List<String> tools,
                          @JsonDeserialize(using=EnterpriseAgenda.Flag.class) Boolean confirmed,
                          @JsonInclude(JsonInclude.Include.NON_NULL) String deviceId,
                          @JsonInclude(JsonInclude.Include.NON_NULL)
                          @JsonDeserialize(using=EnterpriseAgenda.Version.class) Long grantVersion,
                          @JsonInclude(JsonInclude.Include.NON_NULL)
                          @JsonDeserialize(using=EnterpriseAgenda.Version.class) Long memberVersion) {
        public Consent(String tenantId,String url,List<String> tools,Boolean confirmed,String deviceId,Long grantVersion) {
            this(tenantId,url,tools,confirmed,deviceId,grantVersion,null);
        }
        // Preserve reads of historical work_json. An unpinned record cannot authorize a new operation.
        public Consent(String tenantId,String url,List<String> tools,Boolean confirmed) {
            this(tenantId,url,tools,confirmed,null,null);
        }
        public Consent {
            if (!Boolean.TRUE.equals(confirmed) || tenantId==null || tenantId.isBlank() || tools==null ||
                    tools.isEmpty() || new HashSet<>(tools).size()!=tools.size()
                    || tools.stream().anyMatch(t->!CrewPlan.browser(t) || !CrewPlan.TOOLS.contains(t))
                    || (tools.contains(CrewWebSteps.UPLOAD) && !WebObjective.usesTab(tools))
                    || (tools.contains(WebObjective.GOAL) && tools.contains(CrewWebSteps.INTERACT))
                    || (tools.contains("BROWSER_SUBMIT") && !tools.contains("BROWSER_FORM"))) throw denied();
            if (memberVersion!=null && (memberVersion<1 || memberVersion>Integer.MAX_VALUE || deviceId==null
                    || TeamDevices.personal(tenantId) || tools.contains(WebObjective.MEMORY))) throw denied();
            if ((deviceId==null)!=(grantVersion==null) ||
                    (deviceId!=null && (!deviceId.matches("[A-Za-z0-9_-]{1,64}") ||
                            grantVersion<1 || grantVersion>Integer.MAX_VALUE))) throw denied();
            tools=List.copyOf(tools);
            if (tools.contains(WebObjective.MEMORY)) {
                if (tools.size()!=1 || deviceId==null || url==null || !url.matches("[a-f0-9]{64}")) throw denied();
            } else url=WeTaskBrowserReader.validate(url,WebObjective.usesTab(tools));
            if (url.isBlank() || url.length()>1024) throw denied();
        }

        @Override public String toString() { return "Consent[redacted]"; }

        public void checkUrls(String input) {
            var links=WeTaskResearch.URL.matcher(input);
            while (links.find()) {
                if (!url.equals(WeTaskBrowserReader.validate(links.group(),WebObjective.usesTab(tools))))
                    throw new IllegalArgumentException("任务中的网页与本次授权入口不同，请核对后再委派。");
            }
        }

        // Never send tool-derived text, uploaded files or another employee's task description to a form.
        public List<String> plan(String input) {
            if (input==null || input.isBlank() || input.length()>4500 || WeTaskResearch.SENSITIVE.matcher(input).find())
                throw new IllegalArgumentException("请提供不含敏感信息的操作说明，最多 4500 字");
            if (tools.contains(WebObjective.MEMORY)) return tools; // CrewRouting validates against the pinned set.
            checkUrls(input);
            if (tools.contains(WebObjective.GOAL)) {
                WebObjective.forTask(input,tools);
                return List.of(WebObjective.GOAL);
            }
            var dynamic=CrewWebSteps.from(input);
            if (dynamic.isPresent()) {
                dynamic.get().require(tools);
                return List.of(CrewWebSteps.INTERACT);
            }
            if (url.contains("#")) throw new IllegalArgumentException("该页面含有 #/ 路由，请写明动态网页操作，例如「动态网页，读取页面」。");
            var required=CrewPlan.required(input).stream().filter(CrewPlan::browser).toList();
            if (required.isEmpty() && tools.equals(List.of("BROWSER")) && !CrewPlan.browserExcluded(input)) return tools;
            if (required.isEmpty() || !tools.containsAll(required))
                throw new IllegalArgumentException("请在本次任务中写明浏览器操作，并勾选所需权限");
            return required;
        }
    }

    /** Only held for the lifetime of this execution. Never serialize the source excerpts. */
    public static final class Materials {
        private final Map<String,String> inputs=new LinkedHashMap<>();
        private final List<String> proofs=new ArrayList<>();
        private CrewMemory.Manifest manifest;
        private String goal;
        public void addTo(Map<String,String> fields) { fields.putAll(inputs); }
    }

    public Materials collect(Consent consent,String id,String input,Runnable verify,Consumer<String> report) {
        // Do not resume an old, unversioned organization delegation after a re-enrollment.
        if (consent!=null && !TeamDevices.personal(consent.tenantId()) && !consent.tools().contains(WebObjective.MEMORY)
                && consent.memberVersion()==null) throw denied();
        requireCurrent(consent);
        var tenant=consent.tenantId();
        var results=new Materials();
        for (var tool:consent.plan(input)) {
            String label=CrewPlan.label(tool);
            report.accept(tool.equals("BROWSER_SUBMIT")?"请在本机确认表单内容和提交地址":"正在执行："+label);
            Runnable current=()->{ verify.run(); check(consent,results); };
            current.run();
            if (WebObjective.MEMORY.equals(tool)) {
                var bundle=memory.execute(tenant,consent.url(),consent.deviceId(),consent.grantVersion(),id,input,verify,report);
                results.goal=input;
                results.manifest=bundle.manifest();
                results.inputs.putAll(bundle.fields());
                current.run();
                return results;
            }
            var page=WebObjective.GOAL.equals(tool)
                    ? browser.pursue(consent.tenantId(),consent.url(),id,input,consent.tools(),consent,current,report)
                    : CrewWebSteps.INTERACT.equals(tool)
                    ? browser.interact(consent.tenantId(),consent.url(),id,input,consent.tools(),consent,current,report)
                    : browser.actWithProof(consent,tool,id,input,current);
            current.run();
            results.proofs.add(page.proof());
            results.inputs.put("资料 · "+label,privacy.minimize(tenant,page.text()));
            check(consent,results);
            report.accept(label+"已完成");
        }
        return results;
    }

    public String bindLinks(Consent consent,String text) {
        return memory.bindLinks(consent,text);
    }

    /** Store the server-observed membership with one-off organizational work.
     * A saved system revision already includes its membership and session. */
    public Consent pin(Consent consent) {
        requireCurrent(consent);
        if (TeamDevices.personal(consent.tenantId()) || consent.tools().contains(WebObjective.MEMORY)) return consent;
        return browser.pin(consent);
    }

    public void requireCurrent(Consent consent) {
        if (consent==null || consent.deviceId()==null || consent.grantVersion()==null)
            throw new com.finflow.studio.auth.AccessDeniedException("请在当前委派面板重新核对本人设备和权限");
        // No membership can authorize a private browser. The live device proof below
        // binds actor, personal scope, device ID, grant version and current account.
        if (!TeamDevices.personal(consent.tenantId())) directory.scope(consent.tenantId());
        if (consent.tools().contains(WebObjective.MEMORY)) memory.check(consent);
        else browser.requireDevice(consent);
    }

    public void check(Consent consent,Materials results) {
        if (results.manifest!=null) {
            memory.verify(consent.tenantId(),consent.url(),consent.deviceId(),consent.grantVersion(),results.goal,results.manifest,false);
            return;
        }
        requireCurrent(consent);
        for (String proof:results.proofs) browser.requireProof(consent.tenantId(),consent.url(),proof);
    }

    public void learn(Consent consent,Materials results) {
        if (results!=null && results.manifest!=null)
            memory.verify(consent.tenantId(),consent.url(),consent.deviceId(),consent.grantVersion(),results.goal,results.manifest,true);
    }
}
