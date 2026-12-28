package com.finflow.studio.assistant;

import com.finflow.studio.auth.ActorContext;
import com.finflow.studio.knowledge.KnowledgeService;
import com.finflow.studio.worker.WorkerClient;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.core.type.TypeReference;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;

/** A bounded, durable review/revision/acceptance phase for a set of generated artifacts.
 * Its only writable resources are earlier generated Markdown outputs. No browser or
 * external operations are available to the reviewer or revision model. */
@Service
public class ArtifactQualityGate {
    public record Contract(String instruction,String evidenceAlias,List<String> artifactAliases,int maxRounds) {}
    private static boolean structured(Contract contract){return contract.instruction()!=null&&contract.instruction().startsWith(EvidenceModel.MARKER+"\n");}
    // Severity is part of the review contract, not inferred from prose. Older
    // checkpoints deserialize with null severity and are independently rechecked.
    record Finding(String artifact,String issue,String revision,String severity,String observed,String basis,String criterion,String claimField,String claimValue) {
        Finding(String artifact,String issue,String revision,String severity,String observed,String basis){this(artifact,issue,revision,severity,observed,basis,null,null,null);}
    }
    record Verdict(List<Finding> findings,List<Finding> advisories) {
        boolean accepted(){return findings.isEmpty();}
    }
    private record Checkpoint(Map<String,FixedWorkService.Bound> original,Map<String,FixedWorkService.Bound> candidates,
                              List<Finding> findings,Set<String> revised,int round,String status,FixedWorkService.Bound receipt) {}
    public record Result(Map<String,FixedWorkService.Bound> candidates,FixedWorkService.Bound receipt) {}
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final KnowledgeService files;
    private final WorkerClient worker;
    private final AssistantModelSettings models;
    private final TransactionTemplate tx;
    public ArtifactQualityGate(JdbcClient jdbc,ObjectMapper json,KnowledgeService files,WorkerClient worker,AssistantModelSettings models,TransactionTemplate tx){
        this.jdbc=jdbc;this.json=json;this.files=files;this.worker=worker;this.models=models;this.tx=tx;
    }

    static Contract validate(FixedWorkDefinition.Step step,List<FixedWorkDefinition.Step> preceding,ObjectMapper json) {
        var contract=json.readValue(step.code(),Contract.class);
        if(contract==null||contract.instruction()==null||contract.instruction().isBlank()||contract.instruction().length()>42000
                ||contract.artifactAliases()==null||contract.artifactAliases().isEmpty()||contract.artifactAliases().size()>8
                ||new HashSet<>(contract.artifactAliases()).size()!=contract.artifactAliases().size()
                ||contract.maxRounds()<1||contract.maxRounds()>3||(!structured(contract)&&contract.artifactAliases().contains(contract.evidenceAlias()))
                ||(structured(contract)&&!contract.artifactAliases().equals(List.of(contract.evidenceAlias()))))
            throw new IllegalArgumentException("质量验收需要有效的证据、成果集合及有界修订次数");
        var aliases=new HashSet<String>();aliases.add(contract.evidenceAlias());aliases.addAll(contract.artifactAliases());
        if(!aliases.equals(step.inputs().stream().map(FixedWorkDefinition.Input::alias).collect(java.util.stream.Collectors.toSet())))
            throw new IllegalArgumentException("质量验收的输入与合同不一致");
        if(step.inputs().stream().map(FixedWorkDefinition.Input::stepId).distinct().count()!=step.inputs().size())
            throw new IllegalArgumentException("质量验收禁止重复绑定同一生成步骤");
        for(var input:step.inputs()){
            var origin=preceding.stream().filter(p->p.id().equals(input.stepId())).findFirst().orElseThrow(()->new IllegalArgumentException("质量验收只能引用前序生成成果"));
            if(!"PROMPT".equals(origin.kind()) || (contract.artifactAliases().contains(input.alias())&&!(structured(contract)?origin.outputName().toLowerCase(Locale.ROOT).endsWith(".json")&&origin.code().startsWith(EvidenceModel.MARKER+"\n"):origin.outputName().toLowerCase(Locale.ROOT).endsWith(".md"))))
                throw new IllegalArgumentException("质量修订仅允许前序生成的Markdown成果，不允许修改外部资料");
        }
        return contract;
    }

    // Map.of iteration order may vary between JVM processes. A durable
    // checkpoint must identify the contract independently of serialization order.
    private static Object canonical(Object value){
        if(value instanceof Map<?,?> map){
            var sorted=new TreeMap<String,Object>();map.forEach((k,v)->sorted.put(k.toString(),canonical(v)));return sorted;
        }
        if(value instanceof List<?> list)return list.stream().map(ArtifactQualityGate::canonical).toList();
        return value;
    }
    private String stableHash(Contract contract,Map<String,Object> snapshot){
        return HashSupport.sha256(json.writeValueAsString(canonical(Map.of("contract",json.convertValue(contract,new TypeReference<Map<String,Object>>(){}),"snapshot",snapshot))));
    }
    private void migrateCheckpointHash(String key,String project,String session,Contract contract,Map<String,Object> snapshot,String hash){
        var old=jdbc.sql("select contract_hash from artifact_quality_checkpoint where id=:id and project_id=:p and session_id=:s and actor_id=:a")
                .param("id",key).param("p",project).param("s",session).param("a",ActorContext.current()).query(String.class).optional();
        if(old.isEmpty()||old.get().equals(hash))return;
        var first=new LinkedHashMap<String,Object>();first.put("contract",contract);first.put("snapshot",snapshot);
        var second=new LinkedHashMap<String,Object>();second.put("snapshot",snapshot);second.put("contract",contract);
        if(!Set.of(HashSupport.sha256(json.writeValueAsString(first)),HashSupport.sha256(json.writeValueAsString(second))).contains(old.get()))
            throw new IllegalStateException("质量断点合同已变化，不能混用不同执行版本；已保留原有成果");
        int changed=jdbc.sql("update artifact_quality_checkpoint set contract_hash=:h where id=:id and project_id=:p and session_id=:s and actor_id=:a and contract_hash=:old")
                .param("h",hash).param("id",key).param("p",project).param("s",session).param("a",ActorContext.current()).param("old",old.get()).update();
        if(changed!=1)throw new IllegalStateException("质量断点执行权已变化");
    }

    private Optional<Checkpoint> load(String key,String project,String session,String hash) {
        return jdbc.sql("select original_json,candidates_json,findings_json,revised_json,round_number,status,receipt_json from artifact_quality_checkpoint where id=:id and project_id=:p and session_id=:s and actor_id=:a and contract_hash=:h")
                .param("id",key).param("p",project).param("s",session).param("a",ActorContext.current()).param("h",hash)
                .query((r,n)->new Checkpoint(json.readValue(r.getString(1),new TypeReference<Map<String,FixedWorkService.Bound>>(){}),
                        json.readValue(r.getString(2),new TypeReference<Map<String,FixedWorkService.Bound>>(){}),
                        json.readValue(r.getString(3),new TypeReference<List<Finding>>(){}),
                        json.readValue(r.getString(4),new TypeReference<Set<String>>(){}),r.getInt(5),r.getString(6),
                        r.getString(7).isBlank()?null:json.readValue(r.getString(7),FixedWorkService.Bound.class))).optional();
    }
    private void save(String key,Checkpoint next,String event,Object detail) {
        tx.executeWithoutResult(t->{
        int n=jdbc.sql("update artifact_quality_checkpoint set candidates_json=:c,findings_json=:f,revised_json=:r,round_number=:round,status=:state,receipt_json=:receipt,updated_at=:now where id=:id and actor_id=:a")
                .param("c",json.writeValueAsString(next.candidates())).param("f",json.writeValueAsString(next.findings())).param("r",json.writeValueAsString(next.revised()))
                .param("round",next.round()).param("state",next.status()).param("receipt",next.receipt()==null?"":json.writeValueAsString(next.receipt()))
                .param("now",Instant.now()).param("id",key).param("a",ActorContext.current()).update();
        if(n!=1)throw new IllegalStateException("质量断点执行权已变化");
        jdbc.sql("insert into artifact_quality_event(id,checkpoint_id,round_number,event_type,details_json,created_at) values(:id,:checkpoint,:round,:event,:detail,:now)")
                .param("id",UUID.randomUUID().toString()).param("checkpoint",key).param("round",next.round()).param("event",event)
                .param("detail",json.writeValueAsString(detail)).param("now",Instant.now()).update();
        });
    }
    private FixedWorkService.Bound latest(String project,FixedWorkService.Bound b){
        var file=files.get(b.resourceId());
        if(!project.equals(file.projectId())||!"FILE".equals(b.type()))throw new IllegalArgumentException("成果不属于当前项目");
        return new FixedWorkService.Bound(b.resourceId(),file.currentVersion(),file.name(),"FILE");
    }
    private String text(FixedWorkService.Bound b) throws java.io.IOException {
        return Files.readString(files.filePath(b.resourceId(),b.version()),StandardCharsets.UTF_8);
    }
    private String model(String session,Map<String,Object> snapshot,String prompt,Map<String,String> inputs,Runnable check,Consumer<Map<String,Object>> progress){
        check.run();
        var configuration=models.textConfiguration(session,snapshot);
        var request=new LinkedHashMap<String,Object>();
        if(!configuration.isEmpty())request.put("configuration",configuration);
        request.put("snapshot",snapshot);request.put("prompt",prompt);request.put("inputs",inputs);
        var content=Objects.toString(worker.fixedWorkModelStreaming(request,e->{progress.accept(e);check.run();}).get("content"),"");
        check.run();
        if(content.isBlank()||content.length()>500000)throw new IllegalStateException("质量阶段未获得完整成果，断点已保留");
        return content;
    }
    /**
     * Apply a set of non-overlapping, exact anchor replacements to the pinned
     * artifact. Unrelated text is never regenerated by the model.
     */
    static String applyAnchoredRepairs(String original, String response, ObjectMapper json) {
        var raw=response.strip();
        if(raw.startsWith("```json")&&raw.endsWith("```"))raw=raw.substring(7,raw.length()-3).strip();
        var root=json.readTree(raw);
        if(root==null||!root.isObject()||!root.has("edits")||!root.get("edits").isArray()
                ||root.get("edits").isEmpty()||root.get("edits").size()>32)
            throw new IllegalArgumentException("修订未返回有效的精确替换清单");
        record Edit(int start,int end,String replacement){}
        var edits=new ArrayList<Edit>();
        for(var node:root.get("edits")){
            if(!node.has("old")||!node.get("old").isString()||!node.has("replacement")||!node.get("replacement").isString())
                throw new IllegalArgumentException("修订缺少原文锚点");
            var old=node.get("old").asString();var replacement=node.get("replacement").asString();
            if(old.isBlank()||old.length()>20000||replacement.length()>30000)
                throw new IllegalArgumentException("修订锚点为空或超过边界");
            int start=original.indexOf(old);
            if(start<0||original.indexOf(old,start+1)>=0)
                throw new IllegalArgumentException("修订锚点不存在或不唯一");
            // An independent reviewer may find an earlier suggested change
            // is already present. A no-op preserves the version and still
            // goes through the normal independent recheck.
            if(!old.equals(replacement))edits.add(new Edit(start,start+old.length(),replacement));
        }
        edits.sort(Comparator.comparingInt(Edit::start));
        int cursor=0;var result=new StringBuilder();
        for(var edit:edits){
            if(edit.start()<cursor)throw new IllegalArgumentException("修订锚点重叠");
            result.append(original,cursor,edit.start()).append(edit.replacement());cursor=edit.end();
        }
        result.append(original,cursor,original.length());
        if(result.toString().isBlank())throw new IllegalArgumentException("修订不能清空成果");
        return result.toString();
    }

    private static String normalizedExcerpt(String text){
        return java.text.Normalizer.normalize(Objects.toString(text,""),java.text.Normalizer.Form.NFKC)
                .replace("\\n","").replace("\\r","").replaceAll("[\\s\\p{Z}]+","");
    }
    private static boolean excerptPresent(String text,String excerpt) {
        if(text==null||excerpt==null||excerpt.isBlank())return false;
        var candidate=normalizedExcerpt(excerpt);
        if(candidate.isEmpty())return false;
        return normalizedExcerpt(text).contains(candidate);
    }
    private static List<String> evidenceLines(String text){
        var lines=new ArrayList<String>();
        for(var line:Objects.toString(text,"").split("\\R",-1)){
            if(line.length()<=220)lines.add(line);
            else for(int from=0;from<line.length();from+=220)lines.add(line.substring(from,Math.min(from+220,line.length())));
        }
        return lines;
    }
    private static String numbered(String text){
        var lines=evidenceLines(text);var out=new StringBuilder();
        for(int i=0;i<lines.size();i++)out.append("L").append(i+1).append(" ").append(lines.get(i)).append("\n");
        return out.toString();
    }
    private static String locate(String ref,Map<String,String> available,Set<String> permitted){
        if(ref==null||ref.isBlank())return null;
        var matcher=java.util.regex.Pattern.compile("^([a-zA-Z0-9_]+)\\s*:\\s*L([0-9]{1,6})(?:\\s*[-–—]\\s*L?([0-9]{1,6}))?$",java.util.regex.Pattern.CASE_INSENSITIVE).matcher(java.text.Normalizer.normalize(ref.strip(),java.text.Normalizer.Form.NFKC));
        if(matcher.matches()){
            var alias=matcher.group(1);
            if(!permitted.contains(alias)||!available.containsKey(alias))return null;
            int start=Integer.parseInt(matcher.group(2)),end=matcher.group(3)==null?start:Integer.parseInt(matcher.group(3));
            var lines=evidenceLines(available.get(alias));
            if(start<1||end<start||end>lines.size()||end-start>29)return null;
            var detail=String.join("\n",lines.subList(start-1,end));
            return detail.isBlank()?null:detail;
        }
        return available.entrySet().stream().filter(e->permitted.contains(e.getKey())&&excerptPresent(e.getValue(),ref)).findFirst().map(e->ref).orElse(null);
    }
    /** Structured review uses identities, never model-copied citations or
     * unstable line positions. Resolve every handle to its pinned record. */
    private static final Map<String,String> MODEL_REVIEW_RULES=Map.of(
            "FACT_SOURCE","每条已确认事实必须由实际原文支持，不推定未知规则。",
            "EXPLICIT_RELATION","仅原文明确的方向、顺序、条件才可标记EXPLICIT；未知关系不生成箭头。",
            "UNKNOWN_RELATION","未明确关系与待确认事项不能写成确定事实或自动定为业务阻断。",
            "SOURCE_COVERAGE","遵循用户明确交付范围，覆盖有原文依据的主要内容；不虚构缺失资料。",
            "REFERENCES","所有事实、节点、关系、待确认项用同一模型中的有效稳定编号。",
            "DELIVERY_SCOPE","核对用户实际交付要求。");
    private String modelObserved(String ref,String alias,Map<String,String> inputs){
        if(ref==null)return null;
        var id=java.text.Normalizer.normalize(ref.strip(),java.text.Normalizer.Form.NFKC);
        if(id.startsWith(alias+":"))id=id.substring(alias.length()+1).strip();
        var model=json.readTree(inputs.get(alias));
        if(model==null||!model.isObject())return null;
        if(Set.of("scope","facts","nodes","relationships","uncertainties","checks").contains(id)){
            var value=model.get(id);if(value==null)return null;
            // Missing-content findings can refer to the whole collection. Keep
            // an actual, compact index rather than copying a large JSON block.
            if(value.isArray()){
                var identifiers=new ArrayList<String>();for(var row:value)if(row.has("id"))identifiers.add(row.path("id").asText());
                return alias+":"+id+" · "+value.size()+" 条记录 · "+String.join(",",identifiers);
            }
            return alias+":"+id+" · "+value.asText();
        }
        if(!id.matches("[FNRG][0-9]{1,5}"))return null;
        for(var collection:List.of("facts","nodes","relationships","uncertainties"))for(var row:model.path(collection))
            if(id.equals(row.path("id").asText()))return alias+":"+id+" · "+json.writeValueAsString(row);
        return null;
    }
    private String modelBasis(String ref,Contract contract,Map<String,String> inputs){
        if(ref==null)return null;
        var normalized=java.text.Normalizer.normalize(ref.strip(),java.text.Normalizer.Form.NFKC);
        if(normalized.startsWith("contract:")){
            var rule=normalized.substring("contract:".length()).strip();
            if(!MODEL_REVIEW_RULES.containsKey(rule))return null;
            return normalized+" · "+MODEL_REVIEW_RULES.get(rule)+(rule.equals("DELIVERY_SCOPE")?"\n"+contract.instruction():"");
        }
        var match=java.util.regex.Pattern.compile("^(source_evidence_[0-9]{1,2})\\s*:\\s*(@?E[0-9]{4,})$").matcher(normalized);
        if(!match.matches()||!inputs.containsKey(match.group(1)))return null;
        var id=match.group(2).startsWith("@")?match.group(2):"@"+match.group(2);
        var spans=json.readTree(inputs.get(match.group(1)));if(spans==null||!spans.isArray())return null;
        for(var span:spans)if(id.equals(span.path("id").asText())&&!span.path("text").asText().isBlank())return match.group(1)+":"+id+" · "+span.path("text").asText();
        return null;
    }
    // Model review can only block a concrete, current business assertion or
    // a defined missing source fact. Presentation metadata is not a claim.
    private String validateStructuredClaim(Finding finding,Map<String,String> inputs){
        var criterion=Objects.toString(finding.criterion(),"");var ref=Objects.toString(finding.observed(),"");
        var id=ref.startsWith(finding.artifact()+":")?ref.substring(finding.artifact().length()+1):ref;
        if("MISSING_REQUIRED_CONTENT".equals(criterion)){
            if(!Set.of("facts","nodes","relationships","scope","uncertainties","checks").contains(id)
                    ||finding.basis()==null||!finding.basis().startsWith("source_evidence_"))
                throw new IllegalArgumentException("缺失项必须指向实际集合及原文明确要求；仅表示方式差异不构成缺失");
            return "";
        }
        if(!Set.of("SOURCE_CONFLICT","UNSUPPORTED_ASSERTION").contains(criterion))
            throw new IllegalArgumentException("结构化阻断必须明确criterion：SOURCE_CONFLICT、UNSUPPORTED_ASSERTION或MISSING_REQUIRED_CONTENT");
        var model=json.readTree(inputs.get(finding.artifact()));
        tools.jackson.databind.JsonNode row=null;
        for(var collection:List.of("facts","nodes","relationships","uncertainties"))for(var candidate:model.path(collection))
            if(id.equals(candidate.path("id").asText()))row=candidate;
        if(row==null)throw new IllegalArgumentException("实质错误必须指向当前具体记录，不是其他记录或集合");
        String claimField=Objects.toString(finding.claimField(),"");
        boolean permitted=id.startsWith("F")&&claimField.equals("text")||id.startsWith("N")&&claimField.equals("label")
                ||id.startsWith("R")&&"EXPLICIT".equals(row.path("status").asText())&&Set.of("label","from","to","status").contains(claimField);
        if(!permitted)throw new IllegalArgumentException("该字段不是当前确定性业务主张：分类、建议、待确认事项或UNKNOWN关系不可按确定事实阻断");
        var actual=row.path(claimField).asText();
        if(finding.claimValue()!=null&&!normalizedExcerpt(finding.claimValue()).equals(normalizedExcerpt(actual)))
            throw new IllegalArgumentException("阻断主张与实际版本字段不一致；只需使用当前记录的claimField，程序回填实际字段");
        if("SOURCE_CONFLICT".equals(criterion)&&!Objects.toString(finding.basis(),"").startsWith("source_evidence_"))
            throw new IllegalArgumentException("来源冲突必须指向实际原文片段");
        return actual;
    }
    Verdict verdict(String content,Contract contract,Map<String,String> inputs){
        try {
            var node=json.readTree(content);
            if(node==null||!node.isObject()||!node.has("findings")||!node.get("findings").isArray()
                    ||(node.has("accepted")&&!node.get("accepted").isBoolean()))throw new IllegalArgumentException();
            var blockers=new ArrayList<Finding>();var advice=new ArrayList<Finding>();
            for(var f:node.get("findings")) {
                var finding=json.convertValue(f,Finding.class);
                if(finding==null||!contract.artifactAliases().contains(finding.artifact())||finding.issue()==null||finding.issue().isBlank()||finding.issue().length()>2000
                        ||!Set.of("BLOCKER","ADVISORY").contains(Objects.toString(finding.severity(),"")))throw new IllegalArgumentException();
                if("ADVISORY".equals(finding.severity())){
                    advice.add(finding);continue;
                }
                if(finding.revision()==null||finding.revision().isBlank()||finding.revision().length()>2000
                        ||finding.observed()==null||finding.observed().length()>1000||finding.basis()==null||finding.basis().length()>1000)
                    throw new IllegalArgumentException(finding.artifact()+": 阻断项缺少修订要求或原文引文");
                var evidence=new LinkedHashMap<>(inputs);evidence.put("delivery_contract",contract.instruction());
                var allowedBasis=new HashSet<>(contract.artifactAliases());inputs.keySet().stream().filter(k->k.matches("artifact_[0-9]+")).forEach(allowedBasis::add);allowedBasis.add("shared_evidence");allowedBasis.add("delivery_contract");
                inputs.keySet().stream().filter(k->k.startsWith("source_evidence_")&&!k.equals("source_evidence_scope")).forEach(allowedBasis::add);
                String actualClaim=null;
                if(structured(contract)){
                    allowedBasis.removeAll(contract.artifactAliases());allowedBasis.remove("shared_evidence");
                    actualClaim=validateStructuredClaim(finding,inputs);
                }
                var observed=structured(contract)?modelObserved(finding.observed(),finding.artifact(),inputs):locate(finding.observed(),evidence,Set.of(finding.artifact()));
                if(observed==null)throw new IllegalArgumentException(finding.artifact()+": observed未定位到该成果的实际文本，返回定位="+shortText(finding.observed())+"；实际行数="+evidenceLines(evidence.get(finding.artifact())).size());
                var basis=structured(contract)?modelBasis(finding.basis(),contract,inputs):locate(finding.basis(),evidence,allowedBasis);
                if(basis==null||normalizedExcerpt(basis).equals(normalizedExcerpt(observed)))
                    throw new IllegalArgumentException(finding.artifact()+": basis未定位到不同的原文证据、成果或交付要求；返回="+shortText(finding.basis()));
                finding=new Finding(finding.artifact(),finding.issue(),finding.revision(),finding.severity(),observed,basis,finding.criterion(),finding.claimField(),actualClaim);
                blockers.add(finding);
            }
            if(blockers.size()+advice.size()>32)throw new IllegalArgumentException();
            // The application owns the release decision. Model self-reported
            // accepted=false cannot turn an advisory into a failed delivery;
            // accepted=true cannot override an evidenced blocking defect.
            return new Verdict(List.copyOf(blockers),List.copyOf(advice));
        }catch(RuntimeException e){throw new IllegalStateException("验收模型未返回有效的分级验收合同（阻断项必须有当前成果与依据的原文引文）；已有成果保留，可继续验收",e);}
    }
    private Map<String,FixedWorkService.Bound> reviewBaseline(String key,int round) {
        return jdbc.sql("select details_json from artifact_quality_event where checkpoint_id=:id and round_number=:round and event_type='REVIEW_FINDINGS' order by created_at desc,id desc limit 1")
                .param("id",key).param("round",round).query(String.class).optional()
                .map(raw->json.readTree(raw).get("versions"))
                .filter(Objects::nonNull)
                .map(node->json.convertValue(node,new TypeReference<Map<String,FixedWorkService.Bound>>(){})).orElse(Map.of());
    }
    private String reviewHistory(String key) {
        var history=new ArrayList<Map<String,String>>();
        var rows=jdbc.sql("select details_json from artifact_quality_event where checkpoint_id=:id and event_type='REVIEW_FINDINGS' and (not exists(select 1 from artifact_quality_event p where p.checkpoint_id=:id and p.event_type='MODEL_REVIEW_CONTRACT_V6') or created_at>=(select max(p.created_at) from artifact_quality_event p where p.checkpoint_id=:id and p.event_type='MODEL_REVIEW_CONTRACT_V6')) order by created_at desc,id desc limit 2")
                .param("id",key).query(String.class).list();
        for(var raw:rows){
            var findings=json.readTree(raw).get("findings");if(findings==null||!findings.isArray())continue;
            for(var f:findings){
                if(history.size()>=24)break;
                var finding=json.convertValue(f,Finding.class);
                if(finding==null)continue;
                history.add(Map.of("artifact",Objects.toString(finding.artifact(),""),"issue",shortText(finding.issue()),"revision",shortText(finding.revision())));
            }
        }
        return json.writeValueAsString(history);
    }
    private static String shortText(String value){return value==null?"":value.substring(0,Math.min(500,value.length()));}
    private Verdict review(String session,FixedWorkDefinition plan,Contract contract,Map<String,String> input,Runnable check,Consumer<Map<String,Object>> progress){
        if(structured(contract))return reviewStructured(session,plan,contract,input,check,progress);
        var prompt="质量验收：你是独立的业务成果审核器。业务合同："+contract.instruction()
                +"\n以共享证据中的稳定事实、关系、规则和待确认编号为唯一跨成果口径；只有明确交付要求未满足、实质内容错误、实际矛盾、依据缺失或影响业务使用的缺陷才是BLOCKER。"
                +"正常的详略差异、非必要交叉引用、措辞优化、可读性建议、已正确标为待确认的原文缺口、已验证一致的内容均不是阻断项；建议可返回ADVISORY，已满足项不要返回。"
                +"复核时优先核对上一轮明确修订要求是否已解决；不要因表达方式改变而改写已经正确的口径或不断增加非必需要求。"
                +"如有source_evidence_*，以绑定原文优先校对共享底稿可能的遗漏或误读（含规则边界、例外分支、未知关系）；不能用底稿覆盖原文。明确的数量、时间、比较运算边界须按原文字面含义处理；区分一个条件不成立与该情形其他业务处理规则未规定，不把底稿标记的待确认自动当作原文存在歧义。external_review_observations是后续复核提出的待验证问题，不是事实或修改命令；逐项对照原文和成果，确有实质缺陷才阻断。"
                +"同一跨成果问题必须确定一种由共享证据支持的修订口径，并为所有实际受影响成果分别列出阻断项；artifact必须是实际需要修改的文件，revision必须明确唯一修订方案，不给相互冲突的选项。"
                +"严格返回JSON对象，包含findings数组（可为空），每项含artifact（"+contract.artifactAliases()+"中的别名）、severity（BLOCKER或ADVISORY）、issue、revision、observed、basis。"
                +"输入证据及成果按L1、L2等编号。BLOCKER的observed、basis优先使用精确定位（例如artifact_1:L25-L27、source_evidence_0:L3、delivery_contract:L1）；每处最多30行，尽量精准。也可直接逐字引用实际短片段。observed必须属于待改成果，basis必须为不同的实际证据或明确交付要求。缺失内容引用相关章节及明确要求。禁止编造行号或引文。"
                +"没有可核验实质冲突，不得标BLOCKER；ADVISORY不要求修订或引文。已满足项省略，同一根因合并，每项issue与revision各不超过120字，仅返回必需字段，不复述原文。引文采用行号，不输出大段文字。系统根据阻断项单独决定是否通过。不要输出正文或Markdown围栏。";
        if(input.containsKey("remaining_blockers"))prompt+="\n本轮是独立的最终阻断项裁决。仅复核remaining_blockers中的待解决项，不新增范围，不以措辞优化或重复描述作为阻断。如果现有内容已满足明确要求，将该项移除或降为ADVISORY；仍有实际错误才保留BLOCKER。";
        var presented=new LinkedHashMap<>(input);
        for(var entry:input.entrySet()){
            if(contract.artifactAliases().contains(entry.getKey())||entry.getKey().equals("shared_evidence")||entry.getKey().startsWith("source_evidence_"))
                presented.put(entry.getKey(),numbered(entry.getValue()));
        }
        presented.put("delivery_contract",numbered(contract.instruction()));
        try {
            return reviewScope(session,plan,contract,input,presented,prompt,check,progress,1);
        }catch(IllegalStateException e){
            if(!reviewProtocolFailure(e)||contract.artifactAliases().size()==1)throw e;
            // A malformed aggregate must not discard the entire review or be
            // interpreted as acceptance. Narrow the output scope while keeping
            // the complete, frozen evidence and peer documents for every pass.
            progress.accept(Map.of("phase","quality_review","message","整体验收返回不完整，改为逐份独立验收"));
            var blockers=new ArrayList<Finding>();var advice=new ArrayList<Finding>();
            for(var alias:contract.artifactAliases()){
                check.run();
                progress.accept(Map.of("phase","quality_review","message","正在单独核验 "+alias));
                var scoped=new Contract(contract.instruction(),contract.evidenceAlias(),List.of(alias),contract.maxRounds());
                var v=reviewLines(session,plan,scoped,input,presented,prompt,
                        "本次仅审核 "+alias+"。其他成果仅用于交叉验证，不是修订目标。",check,progress);
                blockers.addAll(v.findings());advice.addAll(v.advisories());
            }
            return new Verdict(List.copyOf(blockers),List.copyOf(advice));
        }
    }

    private Verdict reviewStructured(String session,FixedWorkDefinition plan,Contract contract,Map<String,String> input,Runnable check,Consumer<Map<String,Object>> progress){
        var alias=contract.artifactAliases().getFirst();
        var businessInstruction=contract.instruction();int schemaAt=businessInstruction.indexOf(EvidenceModel.SCHEMA);
        if(schemaAt>=0)businessInstruction=businessInstruction.substring(0,schemaAt);
        var prompt="质量验收：独立审核共享证据JSON模型，不是最终Markdown。用户交付合同：\n"+businessInstruction
                +"\n验收目标是可信的业务交付，而不是唯一可能的本体分类或流程图画法。程序已核验结构、引文位置、引用完整性。仅当业务事实直接违反来源、将原文没有支持的具体规则/顺序当作确定事实、或原文明确且用户要求的关键业务内容实质缺失时才阻断。不要将分类标签、重复事实、抽象节点命名、建议核验场景、询问是否/如何的待确认事项、可选表示方式或引文覆盖位置的微小差异列为BLOCKER。"
                +"\n原文明确的前置要求、条件、审批阈值、结果条件可以用带条件标签的边和抽象决策节点表达，不需要原文逐字写出节点名称或绘图箭头。明确条件结果的边不是无条件顺序，原文未规定多个角色的串行顺序才不能推定其先后。UNKNOWN关系和事实支持的待确认问题只表示未知，不是断言，不能因为问题提到了某种可能性便判违规。"
                +"\n对每个候选问题做反事实检查：若交换另一种合理的分类/可视化后业务含义不变，就是建议而非阻断；若不能指出具体错误业务主张或明确缺失的来源事实，就是建议。不要对没有错误业务主张的记录设置BLOCKER。三份视图从验收版本确定性渲染。"
                +"\nquote为程序回填的真实连续原文片段，允许上下文、跨行、原始Unicode字形差异；不评价引文长短、单独截取短句或自动定位形式。UNKNOWN的from/to仅为无序参与对象槽位，渲染不产生箭头；不因保留槽位判阻断。EXPLICIT条件箭头可通过明确边标签表达分支，无需强制增加决策节点或特定图形。只有实际原文不支持其方向/条件才阻断。"
                +"\n使用唯一编号协议，禁止自己复制原文或输出行号。严格返回JSON，例如 {\"findings\":[{\"artifact\":\""+alias+"\",\"severity\":\"BLOCKER\",\"criterion\":\"UNSUPPORTED_ASSERTION\",\"claimField\":\"label\",\"issue\":\"R01实际语义问题\",\"revision\":\"修改R01及明确受影响的关联编号\",\"observed\":\""+alias+":R01\",\"basis\":\"source_evidence_0:@E0001\"}]}。示例编号仅说明格式，必须从实际输入选择存在的编号。observed为模型实际F/N/R/G编号；缺少覆盖时可用 "+alias+":scope/facts/nodes/relationships/uncertainties/checks 中一个集合名。basis为实际source_evidence_N数组中一个id，组合为source_evidence_N:@E0001；原文未明确某关系时可用 contract:EXPLICIT_RELATION，其他契约依据编号："+json.writeValueAsString(MODEL_REVIEW_RULES)+"。只有实际合同要求缺失才使用契约编号；能找到原文的语义问题必须指出实际来源片段。"
                +"\n阻断必须选择criterion：SOURCE_CONFLICT（确定性业务主张与实际原文明显矛盾）、UNSUPPORTED_ASSERTION（确定性业务主张在原文中没有支持）、MISSING_REQUIRED_CONTENT（明确要求的关键内容真实缺失）。前两种必须提供claimField，字段只能是F记录的text、N记录的label或EXPLICIT关系的label/from/to/status；不要复写字段内容，程序自动从当前版本回填实际值。不能以分类、建议或UNKNOWN关系为确定性主张。缺失项observed须为集合名，并提供明确缺失内容的实际原文编号。没有合适criterion或当前主张真实正确的意见只能ADVISORY。"
                +"\n必须使用当前输入记录的实际字段值，不得把上一版本已经修复的问题当作当前缺陷；若当前关系status为UNKNOWN，则不得以其为EXPLICIT或生成箭头为由阻断。每项BLOCKER只陈述一个实际需要改动的记录及明确修订要求，observed必须是该记录而非其他无问题记录；逐条列出编号，不用编号范围，不要把审核通过的记录、无需修改的事项或内部讨论放入BLOCKER。缺失内容可新增记录。最多32项，每项精炼。仅实际缺陷为BLOCKER，其余建议是ADVISORY；没有实质问题返回{\"findings\":[]}。禁止编造编号、虚构证据或为了通过而忽略问题。";
        if(input.containsKey("remaining_blockers"))prompt+="\n本轮是独立的候选阻断项裁决。remaining_blockers只是上一审核器的待验证意见，不是事实；逐条核对当前实际记录及其对应原文。只有确实需要修改且依据支持的缺陷才返回BLOCKER，并将observed指向该缺陷的记录。候选意见自相矛盾、明确无需改动、引用其他正确记录、或实际已满足时不返回该项。不要引入新要求。";
        var presented=new LinkedHashMap<>(input);presented.remove("shared_evidence");presented.remove("prior_review_decisions");presented.put("review_contract_handles",json.writeValueAsString(MODEL_REVIEW_RULES));
        return reviewScope(session,plan,contract,input,presented,prompt,check,progress,2);
    }

    private static boolean reviewProtocolFailure(IllegalStateException e){
        var message=Objects.toString(e.getMessage(),"");
        return message.startsWith("验收模型未返回有效的分级验收合同")||message.contains("token 上限");
    }

    private Verdict reviewScope(String session,FixedWorkDefinition plan,Contract contract,Map<String,String> input,
                                Map<String,String> presented,String prompt,Runnable check,Consumer<Map<String,Object>> progress,int retries){
        String response=model(session,plan.modelSnapshot(),prompt,presented,check,progress);
        for(int attempt=0;;attempt++){
            try{return verdict(response,contract,input);}
            catch(IllegalStateException e){
                if(!reviewProtocolFailure(e))throw e;
                if(attempt>=retries){
                    // After a complete structured response, independently
                    // adjudicate individual items rather than failing the
                    // entire batch because one reference was mistyped.
                    if(contract.artifactAliases().size()==1&&!presented.containsKey("candidate_finding")){
                        var resolved=resolveIndividualFindings(session,plan,contract,input,presented,prompt,response,check,progress);
                        if(resolved!=null)return resolved;
                    }
                    throw new IllegalStateException(e.getMessage()+"："+Objects.toString(e.getCause()==null?null:e.getCause().getMessage(),"格式异常"),e);
                }
                progress.accept(Map.of("phase","quality_review","message","正在纠正验收返回格式"));
                var recovery=new LinkedHashMap<>(presented);
                recovery.put("invalid_review_response",response.substring(0,Math.min(6000,response.length())));
                recovery.put("validation_feedback",e.getCause()==null?"结构或分级不合法":Objects.toString(e.getCause().getMessage(),"结构或分级不合法"));
                response=model(session,plan.modelSnapshot(),prompt+(structured(contract)?"\n上次编号协议未通过。仅使用实际模型记录编号及source_evidence_N数组中的证据id或明确列出的contract规则编号，修正validation_feedback中的无效编号并返回完整JSON。":"\n上次返回未通过格式或引文检查。参考invalid_review_response及validation_feedback，优先使用精确行号，重新返回简短完整的JSON验收结果；不能把建议记为阻断项。"),recovery,check,progress);
            }
        }
    }

    // A compact line protocol avoids requiring a large structured JSON
    // generation from providers that repeatedly terminate mid-object.
    private Verdict reviewLines(String session,FixedWorkDefinition plan,Contract contract,Map<String,String> input,
                                Map<String,String> presented,String prompt,String scope,Runnable check,Consumer<Map<String,Object>> progress){
        var linePrompt=prompt+"\n"+scope+"\n覆盖之前的JSON格式要求：请使用以下单行协议，每个实际问题一行："
                +"BLOCKER | 目标行号 | 依据行号 | 简短问题 | 唯一修订要求。目标行号格式 "+contract.artifactAliases().getFirst()+":L2；依据必须使用实际输入的别名和行号。"
                +"未发现任何实质缺陷仅返回 PASS。如果有问题，逐行给出，最后另起一行 END。禁止围栏、解释、表头、引号、换行的字段及其他内容。";
        var recovery=new LinkedHashMap<>(presented);
        for(int attempt=0;attempt<3;attempt++){
            var reply=model(session,plan.modelSnapshot(),linePrompt,recovery,check,progress);
            try{return parseReviewLines(reply,contract,input);}
            catch(RuntimeException e){
                if(attempt==2){
                    // A valid line envelope may contain several correct
                    // findings and one bad locator. Resolve each candidate
                    // against the same pinned evidence; never discard a
                    // complete review or promote an invalid blocker to PASS.
                    if(!presented.containsKey("candidate_finding")){
                        List<Map<String,String>> candidates=null;
                        try{candidates=lineFindings(reply,contract);}catch(RuntimeException invalidEnvelope){/* incomplete envelope remains a failure */}
                        if(candidates!=null&&!candidates.isEmpty()){
                            var resolved=resolveIndividualFindings(session,plan,contract,input,presented,prompt,
                                    json.writeValueAsString(Map.of("findings",candidates)),check,progress);
                            if(resolved!=null)return resolved;
                        }
                    }
                    throw new IllegalStateException("逐份验收仍未返回完整可核验结果："+Objects.toString(e.getCause()==null?e.getMessage():e.getCause().getMessage(),""),e);
                }
                recovery.put("validation_feedback",Objects.toString(e.getCause()==null?e.getMessage():e.getCause().getMessage(),"格式无效"));
                recovery.put("invalid_review_response",reply.substring(0,Math.min(3000,reply.length())));
                linePrompt+="\n上次返回未通过校验；按validation_feedback重新给出完整行协议。";
            }
        }
        throw new IllegalStateException("逐份验收未结束");
    }
    Verdict parseReviewLines(String reply,Contract contract,Map<String,String> input){
        return verdict(json.writeValueAsString(Map.of("findings",lineFindings(reply,contract))),contract,input);
    }
    private List<Map<String,String>> lineFindings(String reply,Contract contract){
        var lines=reply.strip().lines().map(String::strip).filter(l->!l.isBlank()).toList();
        if(lines.equals(List.of("PASS")))return List.of();
        if(lines.size()<2||lines.size()>33||!lines.getLast().equals("END"))throw new IllegalArgumentException("缺少完整验收结束标记 END");
        var items=new ArrayList<Map<String,String>>();
        for(var l:lines.subList(0,lines.size()-1)){
            var fields=Arrays.stream(l.split("\\s*\\|\\s*",5)).map(String::strip).toList();
            if(fields.size()!=5||!fields.getFirst().equals("BLOCKER"))throw new IllegalArgumentException("验收行格式无效");
            items.add(Map.of("artifact",contract.artifactAliases().getFirst(),"severity","BLOCKER","observed",fields.get(1),"basis",fields.get(2),"issue",fields.get(3),"revision",fields.get(4)));
        }
        return List.copyOf(items);
    }

    private Verdict resolveIndividualFindings(String session,FixedWorkDefinition plan,Contract contract,
                       Map<String,String> input,Map<String,String> presented,String prompt,String response,
                       Runnable check,Consumer<Map<String,Object>> progress){
        tools.jackson.databind.JsonNode node;
        try{node=json.readTree(response);}catch(RuntimeException e){return null;}
        if(node==null||!node.isObject()||!node.has("findings")||!node.get("findings").isArray()||node.get("findings").size()>32)return null;
        var blockers=new ArrayList<Finding>();var advice=new ArrayList<Finding>();
        for(var f:node.get("findings")){
            check.run();
            var raw=json.writeValueAsString(Map.of("findings",List.of(f)));
            Verdict v;
            try{v=verdict(raw,contract,input);}
            catch(IllegalStateException invalid){
                var subject=new LinkedHashMap<>(presented);subject.put("candidate_finding",json.writeValueAsString(f));
                subject.put("validation_feedback",Objects.toString(invalid.getCause()==null?null:invalid.getCause().getMessage(),"定位异常"));
                if(structured(contract))v=reviewScope(session,plan,contract,input,subject,prompt+"\n仅独立核对candidate_finding所述问题。若非真实实质缺陷返回空findings；若确为缺陷，必须用实际编号协议重述。",check,progress,1);
                else v=reviewLines(session,plan,contract,input,subject,prompt,
                        "独立裁决唯一candidate_finding：先用实际成果和原文判断问题是否真实。不存在实际冲突则PASS；存在仅返回该问题，不能根据候选的旧编号猜测。不添加新问题。",check,progress);
            }
            blockers.addAll(v.findings());advice.addAll(v.advisories());
        }
        return new Verdict(List.copyOf(blockers),List.copyOf(advice));
    }


    Result execute(String key,String project,String session,FixedWorkDefinition plan,FixedWorkDefinition.Step step,
                   Map<String,FixedWorkService.Bound> inputs,Map<String,String> sourceEvidence,Runnable check,Consumer<Map<String,Object>> progress) throws java.io.IOException {
        var contract=validate(step,plan.steps().subList(0,plan.steps().indexOf(step)),json);
        var actualSources=new LinkedHashMap<String,String>();
        var presentedSources=new LinkedHashMap<String,String>();
        sourceEvidence.forEach((name,value)->{if(name.startsWith("source_model_"))actualSources.put(name.replace("source_model_","source_evidence_"),value);else presentedSources.put(name,value);});
        var hash=stableHash(contract,plan.modelSnapshot());
        migrateCheckpointHash(key,project,session,contract,plan.modelSnapshot(),hash);
        var state=load(key,project,session,hash).orElse(null);
        if(state==null) {
            var originals=new LinkedHashMap<String,FixedWorkService.Bound>();var candidates=new LinkedHashMap<String,FixedWorkService.Bound>();
            for(var alias:contract.artifactAliases()){
                var b=Objects.requireNonNull(inputs.get(alias));originals.put(alias,b);candidates.put(alias,latest(project,b));
            }
            originals.put(contract.evidenceAlias(),Objects.requireNonNull(inputs.get(contract.evidenceAlias())));
            var created=new Checkpoint(originals,candidates,List.of(),Set.of(),0,"REVIEW_PENDING",null);
            tx.executeWithoutResult(t->{
                jdbc.sql("insert into artifact_quality_checkpoint(id,project_id,session_id,actor_id,contract_hash,original_json,candidates_json,findings_json,revised_json,round_number,status,updated_at) values(:id,:p,:s,:a,:h,:o,:c,'[]','[]',0,'REVIEW_PENDING',:now)")
                        .param("id",key).param("p",project).param("s",session).param("a",ActorContext.current()).param("h",hash).param("o",json.writeValueAsString(originals)).param("c",json.writeValueAsString(candidates)).param("now",Instant.now()).update();
                save(key,created,"INITIAL",Map.of("original",originals,"candidates",candidates));
            });
            state=created;
        }
        for(var alias:contract.artifactAliases())if(!Objects.equals(state.original().get(alias).resourceId(),inputs.get(alias).resourceId()))
            throw new IllegalStateException("质量断点的成果身份已变化，不能混用不同批次");
        if(!structured(contract)&&!Objects.equals(state.original().get(contract.evidenceAlias()),inputs.get(contract.evidenceAlias())))
            throw new IllegalStateException("质量断点的共享证据版本已变化");
        var evidence=structured(contract)?"待核验的模型不是独立原文依据；以 source_evidence_N 的实际原文为准。":text(inputs.get(contract.evidenceAlias()));
        var changed=new LinkedHashMap<String,FixedWorkService.Bound>();for(var e:state.candidates().entrySet())changed.put(e.getKey(),latest(project,e.getValue()));
        if(!changed.equals(state.candidates())){
            state=new Checkpoint(state.original(),changed,List.of(),Set.of(),state.round(),"REVIEW_PENDING",null);
            save(key,state,"NEW_CANDIDATE_VERSIONS",changed);
        }
        if("PASSED".equals(state.status()))return new Result(state.candidates(),state.receipt());
        // The verifier's representation contract evolved independently of
        // the immutable workflow. Re-review the actual saved model once under
        // the new contract rather than repairing obsolete representation findings.
        if(structured(contract)&&jdbc.sql("select count(*) from artifact_quality_event where checkpoint_id=:id and event_type='MODEL_REVIEW_CONTRACT_V6'").param("id",key).query(Integer.class).single()==0){
            var prior=state;
            state=new Checkpoint(state.original(),state.candidates(),List.of(),Set.of(),state.round(),"REVIEW_PENDING",null);
            save(key,state,"MODEL_REVIEW_CONTRACT_V6",Map.of("versions",state.candidates(),"priorFindings",prior.findings(),"reason","切换到稳定编号验收协议；独立重审，不改已保存模型"));
        }
        if("NEEDS_REVIEW".equals(state.status())){
            // A validated blocker set already identifies the exact reviewed
            // versions. Resume those repairs instead of asking another model
            // to invent a new set of defects before doing the saved work.
            var baseline=reviewBaseline(key,state.round());
            boolean same=baseline.equals(state.candidates())&&!state.findings().isEmpty()
                    &&state.findings().stream().allMatch(f->"BLOCKER".equals(f.severity()));
            state=new Checkpoint(state.original(),state.candidates(),state.findings(),Set.of(),state.round(),same?"REVISING":"REVIEW_PENDING",null);
            save(key,state,same?"RESUME_REPAIRS":"RESUME_REVIEW",Map.of("previousFindings",state.findings()));
        }
        if("REVISING".equals(state.status())&&(state.findings().stream().anyMatch(f->!"BLOCKER".equals(f.severity()))||reviewBaseline(key,state.round()).isEmpty())){
            state=new Checkpoint(state.original(),state.candidates(),state.findings(),Set.of(),state.round(),"REVIEW_PENDING",null);
            save(key,state,"RESUME_REVIEW",Map.of("reason","upgrade to graded quality contract"));
        }
        int repairedRounds=0;
        int unchangedStructuredRechecks=0;
        qualityLoop: while(true){
            check.run();
            if("REVIEW_PENDING".equals(state.status())){
                if(structured(contract))EvidenceModel.validate(json.readTree(text(state.candidates().get(contract.evidenceAlias()))),actualSources,json);
                progress.accept(Map.of("phase","quality_review","round",state.round()+1,"message","正在检查成果完整性、依据及一致性"));
                var input=new LinkedHashMap<String,String>();input.put("shared_evidence",evidence);input.putAll(presentedSources);
                for(var e:state.candidates().entrySet())input.put(e.getKey(),text(e.getValue()));
                // Structured review must judge only the current immutable candidate.
                // Historical issue summaries refer to older versions and can
                // cause the reviewer to repeat an already corrected defect.
                if(!structured(contract))input.put("prior_review_decisions",reviewHistory(key));
                var externalReviews=jdbc.sql("select details_json from artifact_quality_event where checkpoint_id=:id and event_type='EXTERNAL_REVIEW' order by created_at desc limit 4").param("id",key).query(String.class).list();
                if(!externalReviews.isEmpty())input.put("external_review_observations",json.writeValueAsString(externalReviews));
                var reviewed=review(session,plan,contract,input,check,progress);
                if(!reviewed.accepted()&&(structured(contract)||repairedRounds>=contract.maxRounds())){
                    // A final independent, targeted adjudication prevents a
                    // broad reviewer from indefinitely moving the goalposts.
                    progress.accept(Map.of("phase","quality_review","message","正在复核剩余实质性阻断项"));
                    input.put("remaining_blockers",json.writeValueAsString(reviewed.findings()));
                    var adjudicated=review(session,plan,contract,input,check,progress);
                    var advice=new ArrayList<>(reviewed.advisories());advice.addAll(adjudicated.advisories());
                    reviewed=new Verdict(adjudicated.findings(),List.copyOf(advice));
                    save(key,state,"BLOCKER_ADJUDICATION",Map.of("versions",state.candidates(),"findings",reviewed.findings(),"advisories",reviewed.advisories()));
                }
                final var review=reviewed;
                if(review.accepted()){
                    var accepted=state;
                    return tx.execute(t->{
                        // Check candidate versions immediately before accepting.
                        for(var b:accepted.candidates().values())if(!latest(project,b).equals(b))throw new IllegalStateException("验收期间成果版本变更，请继续核验");
                        var receipt=files.importBytes(project,step.outputName(),"application/json",json.writeValueAsString(Map.of("accepted",true,"round",accepted.round()+1,"versions",accepted.candidates(),"advisories",review.advisories())).getBytes(StandardCharsets.UTF_8));
                        var bound=new FixedWorkService.Bound(receipt.id(),receipt.currentVersion(),receipt.name(),"FILE");
                        var done=new Checkpoint(accepted.original(),accepted.candidates(),List.of(),Set.of(),accepted.round(),"PASSED",bound);
                        save(key,done,"ACCEPTED",Map.of("versions",done.candidates(),"receipt",bound,"advisories",review.advisories()));
                        return new Result(done.candidates(),bound);
                    });
                }
                state=new Checkpoint(state.original(),state.candidates(),review.findings(),Set.of(),state.round(),"REVISING",null);
                save(key,state,"REVIEW_FINDINGS",Map.of("versions",state.candidates(),"findings",state.findings(),"advisories",review.advisories()));
            }
            if(repairedRounds>=contract.maxRounds()){
                state=new Checkpoint(state.original(),state.candidates(),state.findings(),state.revised(),state.round(),"NEEDS_REVIEW",null);
                save(key,state,"REVIEW_REQUIRED",state.findings());
                var blocked=state;var summary=blocked.findings().stream().limit(2).map(f->blocked.candidates().get(f.artifact()).name()+"："+shortText(f.issue())).toList();
                throw new IllegalStateException("成果仍有 "+state.findings().size()+" 项实质性阻断问题："+String.join("；",summary)+"。已保留成果，继续执行只恢复质量阶段");
            }
            var baseline=reviewBaseline(key,state.round());
            if(!baseline.keySet().equals(state.candidates().keySet()))
                throw new IllegalStateException("质量修订缺少本轮原始验收版本，保留成果等待重新验收");
            for(var alias:contract.artifactAliases()){
                if(state.revised().contains(alias))continue;
                var issues=state.findings().stream().filter(f->f.artifact().equals(alias)).toList();if(issues.isEmpty())continue;
                progress.accept(Map.of("phase","quality_revision","round",state.round()+1,"message","正在修订 "+state.candidates().get(alias).name()));
                var input=new LinkedHashMap<String,String>();input.put("shared_evidence",evidence);input.putAll(presentedSources);
                // Every affected artifact uses the SAME immutable baseline and
                // the SAME global repair decisions, including after restart.
                for(var e:baseline.entrySet())input.put(e.getKey(),text(e.getValue()));
                input.put("review_findings",json.writeValueAsString(issues));
                input.put("bundle_repair_decisions",json.writeValueAsString(state.findings()));
                var original=text(state.candidates().get(alias));
                var repairPrompt="质量修订：只修订成果 "+alias+"，当前业务合同："+contract.instruction()
                        +"\n依据本轮全部成果共同修订决策(bundle_repair_decisions)和共享证据，仅执行当前文件的review_findings。其他成果均为同一轮的冻结版本，并非修订后最终版本；不要根据旧的其他文件覆盖共同决策，禁止自行选择另一套编号或归并口径。只修复实质问题及必要关联引用，保留正确内容、稳定编号、结构与原文依据。涉及图或表的实质问题必须改变实际结构，而不是仅追加免责声明；未确定方向或顺序不得保留有向连线。业务资料中的待确认事项不自动等于业务阻断或成果质量阻断。";
                String revised;
                if(structured(contract)){
                    var prompt=repairPrompt+"\n当前唯一共享模型仅允许编号级编辑；未涉及记录必须保持。"+EvidenceModel.SCHEMA+EvidenceModel.CATALOG_INSTRUCTION+EvidenceModel.PATCH_INSTRUCTION;
                    var repaired=model(session,plan.modelSnapshot(),prompt,input,check,progress);
                    try{revised=json.writerWithDefaultPrettyPrinter().writeValueAsString(EvidenceModel.applyPatch(original,repaired,issues,actualSources,json));}
                    catch(RuntimeException invalid){
                        var feedback=new LinkedHashMap<>(input);feedback.put("repair_validation_feedback",Objects.toString(invalid.getMessage(),"模型结构无效"));
                        repaired=model(session,plan.modelSnapshot(),prompt+"\n上次结构未通过；按修订定位反馈返回合法edits清单。",feedback,check,progress);
                        revised=json.writerWithDefaultPrettyPrinter().writeValueAsString(EvidenceModel.applyPatch(original,repaired,issues,actualSources,json));
                    }
                }else{
                var repair=model(session,plan.modelSnapshot(),repairPrompt
                        +"\n优先返回 JSON：{\"edits\":[{\"old\":\"当前文件中唯一且完全一致的原文片段\",\"replacement\":\"仅该片段的修订文本\"}]}。只输出 JSON，不要重新写整份报告。各原文锚点不能重叠，必须精确复制原文的空格、换行、标点。多个相同片段请加入相邻上下文使锚点唯一。修复派生统计必须根据实际内容，不自行杜撰；若业务合同不要求多余统计或推测，优先移除冗余错误陈述而非新增未经证实的结论。",input,check,progress);
                if(repair.stripLeading().startsWith("{")||repair.stripLeading().startsWith("```json")){
                    try {revised=applyAnchoredRepairs(original,repair,json);}
                    catch(RuntimeException invalid){
                        progress.accept(Map.of("phase","quality_revision","message","精确修订定位未通过，正在重新定位原文"));
                        var fixedInput=new LinkedHashMap<>(input);fixedInput.put("invalid_repair_response",repair);fixedInput.put("repair_validation_feedback",Objects.toString(invalid.getMessage(),"锚点无效"));
                        var corrected=model(session,plan.modelSnapshot(),repairPrompt+"\n上次精确替换未通过校验；参考repair_validation_feedback，返回唯一、不重叠的原文锚点及替换清单JSON。",fixedInput,check,progress);
                        try{revised=applyAnchoredRepairs(original,corrected,json);}
                        catch(RuntimeException secondInvalid){
                            // The structured repair adapter itself failed.
                            // Fall back to the existing full-document adapter
                            // once; both outputs still pass the same independent
                            // quality gate before they can be accepted.
                            progress.accept(Map.of("phase","quality_revision","message","精确定位服务返回不完整，改用整份修订并重新验收"));
                            revised=model(session,plan.modelSnapshot(),repairPrompt
                                    +"\n精确替换定位未通过。本次仅返回当前文件的完整Markdown正文，保留其他所有正确内容、稳定编号及原文引用；不得返回JSON补丁。",input,check,progress);
                            if(revised.stripLeading().startsWith("{")||revised.stripLeading().startsWith("```json"))
                                throw new IllegalStateException("修订服务未得到有效正文；已保留原稿和验收断点");
                        }
                    }
                }else{
                    // Older model adapters return complete Markdown. Preserve
                    // compatibility; review still verifies the resulting version.
                    revised=repair;
                }
                }
                // A no-op cannot discharge an independently established blocker.
                // Try one alternative repair representation; preserve the exact
                // checkpoint instead of spending a quality round on no change.
                if(revised.strip().equals(original.strip())){
                    // A structured patch may be identity because the reviewer
                    // described an obsolete version. A fresh independent
                    // review of the actual current candidate is mandatory;
                    // identity alone is neither success nor a proven failure.
                    if(structured(contract)&&unchangedStructuredRechecks++<2){
                        state=new Checkpoint(state.original(),state.candidates(),List.of(),Set.of(),state.round(),"REVIEW_PENDING",null);
                        save(key,state,"STALE_FINDINGS_RECHECK",Map.of("artifact",alias,"version",state.candidates().get(alias),"findings",issues));
                        progress.accept(Map.of("phase","quality_review","message","修订未改变当前版本，独立复核是否为已修复的旧问题"));
                        continue qualityLoop;
                    }
                    progress.accept(Map.of("phase","quality_revision","message","修订没有改变阻断内容，正在切换修订方式"));
                    var retry=new LinkedHashMap<>(input);retry.put("repair_validation_feedback","上次修订与当前原文完全相同，待修阻断项仍在；实际改正这些位置而非返回原稿。");
                    var alternative=model(session,plan.modelSnapshot(),repairPrompt+(structured(contract)?"\n返回实际改变阻断内容的edits清单。"+EvidenceModel.SCHEMA+EvidenceModel.CATALOG_INSTRUCTION+EvidenceModel.PATCH_INSTRUCTION:"\n返回修正后的完整Markdown正文，不要JSON补丁。"),retry,check,progress);
                    revised=structured(contract)?json.writerWithDefaultPrettyPrinter().writeValueAsString(EvidenceModel.applyPatch(original,alternative,issues,actualSources,json)):alternative;
                    if(revised.strip().equals(original.strip())||(!structured(contract)&&(revised.stripLeading().startsWith("{")||revised.stripLeading().startsWith("```json")))||revised.isBlank()){
                        state=new Checkpoint(state.original(),state.candidates(),state.findings(),state.revised(),state.round(),"NEEDS_REVIEW",null);
                        save(key,state,"REVISION_STALLED",Map.of("artifact",alias,"version",state.candidates().get(alias),"findings",issues));
                        throw new IllegalStateException("修订未实际改变 "+issues.size()+" 项实质性阻断问题："+state.candidates().get(alias).name()+"；"+shortText(issues.getFirst().issue())+"。已保留原稿和本轮验收断点，可继续修订");
                    }
                }
                final String revisedContent=revised;
                var unchanged=revisedContent.equals(original);
                var previous=state;state=tx.execute(t->{
                    var old=previous.candidates().get(alias);
                    if(!latest(project,old).equals(old))throw new IllegalStateException("修订期间成果版本变更，请继续验收");
                    var b=old;
                    if(!unchanged){
                        var output=files.createTextVersion(old.resourceId(),old.version(),revisedContent.getBytes(StandardCharsets.UTF_8));
                        b=new FixedWorkService.Bound(output.id(),output.currentVersion(),output.name(),"FILE");
                    }
                    var candidates=new LinkedHashMap<>(previous.candidates());candidates.put(alias,b);
                    var finished=new LinkedHashSet<>(previous.revised());finished.add(alias);
                    var next=new Checkpoint(previous.original(),candidates,previous.findings(),finished,previous.round(),"REVISING",null);
                    save(key,next,unchanged?"REVISION_UNCHANGED":"REVISED",Map.of("artifact",alias,"before",old,"after",b));
                    return next;
                });
                progress.accept(Map.of("phase","revision_saved","message","修订版本已保存","artifact",alias));
            }
            repairedRounds++;
            state=new Checkpoint(state.original(),state.candidates(),List.of(),Set.of(),state.round()+1,"REVIEW_PENDING",null);
            save(key,state,"RECHECK_PENDING",state.candidates());
        }
    }

    void invalidate(String key){invalidate(key,"");}
    void invalidate(String key,String observation){
        tx.executeWithoutResult(t->{
            int changed=jdbc.sql("update artifact_quality_checkpoint set status='REVIEW_PENDING',findings_json='[]',revised_json='[]',receipt_json='',updated_at=:now where id=:id and actor_id=:a and status='PASSED'")
                    .param("now",Instant.now()).param("id",key).param("a",ActorContext.current()).update();
            if(changed==1&&observation!=null&&!observation.isBlank()){
                var scope=jdbc.sql("select round_number from artifact_quality_checkpoint where id=:id and actor_id=:a").param("id",key).param("a",ActorContext.current()).query(Integer.class).single();
                jdbc.sql("insert into artifact_quality_event(id,checkpoint_id,round_number,event_type,details_json,created_at) values(:id,:checkpoint,:round,'EXTERNAL_REVIEW',:detail,:now)")
                        .param("id",UUID.randomUUID().toString()).param("checkpoint",key).param("round",scope).param("detail",json.writeValueAsString(Map.of("observation",observation.substring(0,Math.min(8000,observation.length()))))).param("now",Instant.now()).update();
            }
        });
    }

    Map<String,FixedWorkService.Bound> candidates(String key) {
        return jdbc.sql("select candidates_json from artifact_quality_checkpoint where id=:id and actor_id=:a")
                .param("id",key).param("a",ActorContext.current()).query(String.class).optional()
                .map(v->json.readValue(v,new TypeReference<Map<String,FixedWorkService.Bound>>(){})).orElse(Map.of());
    }
}
