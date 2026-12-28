package com.finflow.studio.teamops;

import com.finflow.studio.assistant.CrewPlan;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.springframework.stereotype.Service;
import tools.jackson.databind.annotation.JsonDeserialize;

import java.util.*;
import java.util.function.Consumer;

import static com.finflow.studio.teamops.TeamDirectory.denied;

/** Single-run browser authority is never imported from a message, a model response or a prior run. */
@Service
public class CrewDesktop {
    private final TeamDirectory directory;
    private final WeTaskBrowserReader browser;
    private final WeTaskResearch privacy;

    public CrewDesktop(TeamDirectory directory,WeTaskBrowserReader browser,WeTaskResearch privacy) {
        this.directory=directory;
        this.browser=browser;
        this.privacy=privacy;
    }

    public record Consent(String tenantId,String url,List<String> tools,
                          @JsonDeserialize(using=EnterpriseAgenda.Flag.class) Boolean confirmed,
                          @JsonInclude(JsonInclude.Include.NON_NULL) String deviceId,
                          @JsonInclude(JsonInclude.Include.NON_NULL)
                          @JsonDeserialize(using=EnterpriseAgenda.Version.class) Long grantVersion) {
        // Preserve reads of historical work_json. An unpinned record cannot authorize a new operation.
        public Consent(String tenantId,String url,List<String> tools,Boolean confirmed) {
            this(tenantId,url,tools,confirmed,null,null);
        }
        public Consent {
            if (!Boolean.TRUE.equals(confirmed) || tenantId==null || tenantId.isBlank() || tools==null ||
                    tools.isEmpty() || new HashSet<>(tools).size()!=tools.size()
                    || tools.stream().anyMatch(t->!CrewPlan.browser(t) || !CrewPlan.TOOLS.contains(t))
                    || (tools.contains("BROWSER_SUBMIT") && !tools.contains("BROWSER_FORM"))) throw denied();
            if ((deviceId==null)!=(grantVersion==null) ||
                    (deviceId!=null && (!deviceId.matches("[A-Za-z0-9_-]{1,64}") ||
                            grantVersion<1 || grantVersion>Integer.MAX_VALUE))) throw denied();
            tools=List.copyOf(tools);
            url=WeTaskBrowserReader.validate(url);
            if (url.isBlank() || url.length()>1024) throw denied();
        }

        @Override public String toString() { return "Consent[redacted]"; }

        // Never send tool-derived text, uploaded files or another employee's task description to a form.
        public List<String> plan(String input) {
            if (input==null || input.isBlank() || input.length()>4500 || WeTaskResearch.SENSITIVE.matcher(input).find())
                throw new IllegalArgumentException("请提供不含敏感信息的操作说明，最多 4500 字");
            var links=WeTaskResearch.URL.matcher(input);
            while (links.find()) {
                if (!url.equals(WeTaskBrowserReader.validate(links.group())))
                    throw new IllegalArgumentException("操作说明中的地址与本次授权页面不符");
            }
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
        public void addTo(Map<String,String> fields) { fields.putAll(inputs); }
    }

    public Materials collect(Consent consent,String id,String input,Runnable verify,Consumer<String> report) {
        requireCurrent(consent);
        var tenant=consent.tenantId();
        var results=new Materials();
        for (var tool:consent.plan(input)) {
            String label=CrewPlan.label(tool);
            report.accept(tool.equals("BROWSER_SUBMIT")?"请在本机确认表单内容和提交地址":"正在执行："+label);
            Runnable current=()->{ verify.run(); check(consent,results); };
            current.run();
            var page=browser.actWithProof(consent,tool,id,input,current);
            current.run();
            results.proofs.add(page.proof());
            results.inputs.put("资料 · "+label,privacy.minimize(tenant,page.text()));
            check(consent,results);
            report.accept(label+"已完成");
        }
        return results;
    }

    public void requireCurrent(Consent consent) {
        if (consent==null || consent.deviceId()==null || consent.grantVersion()==null)
            throw new com.finflow.studio.auth.AccessDeniedException("请在当前委派面板重新核对本人设备和权限");
        directory.scope(consent.tenantId());
        browser.requireDevice(consent);
    }

    public void check(Consent consent,Materials results) {
        requireCurrent(consent);
        for (String proof:results.proofs) browser.requireProof(consent.tenantId(),consent.url(),proof);
    }
}
