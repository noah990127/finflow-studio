package com.finflow.studio.assistant;

import tools.jackson.databind.ObjectMapper;
import java.text.Normalizer;
import java.util.*;

/** Data-only, evidence-backed view contract. The renderer never infers a flow
 * edge, rule, or business blocker. Independent semantic review precedes views. */
final class EvidenceModel {
    static final String MARKER="EVIDENCE_MODEL_V1";
    static final Set<String> VIEWS=Set.of("FLOW","GAPS","REPORT");
    static final String SCHEMA="""
            输出严格JSON对象（无代码围栏）：{schema:"evidence-model-v1",scope:"范围和限制",facts:[{id:"F01",kind:"RULE",text:"原文明确的事实",source:"source_evidence_0",quote:"@E0001",location:"证据编号"}],nodes:[{id:"N01",label:"已明确的流程动作/决策",factIds:["F01"]}],relationships:[{id:"R01",kind:"FLOW",from:"N01",to:"N02",label:"原文明确的条件或关系",status:"EXPLICIT",factIds:["F01"],gapId:""}],uncertainties:[{id:"G01",question:"可回答的未明确事项",factIds:["F01"],impact:"影响分析",priority:"HIGH",owner:"建议确认对象",nextStep:"建议核对动作"}],checks:[{question:"建议核验场景或能力问题（不是已执行结果）",factIds:["F01"],gapIds:["G01"]}]}。
            facts.kind 只能为 OBJECT、ROLE、RULE、STATE、DATA、EVENT、OTHER；每个事实必须引用程序编号的原文片段；程序回填可逐字定位的真实引文。不要把推演、假设或缺失规则写成事实。节点只列原文支持的动作/决策；各ID全局唯一稳定ASCII：F/N/R/G开头加数字。relationships.kind 为 FLOW 或 ASSOCIATION；仅 FLOW 可在流程图中生成箭头，FLOW的from/to均为节点；ASSOCIATION可关联事实或节点。status=EXPLICIT 表示原文明确给出这个方向/顺序/条件，必须有对应factIds，gapId为空；status=UNKNOWN 表示关系未明确，from/to只是两个无序参与对象的存储字段，必须引用真实G编号，不得在流程图绘制任何方向箭头（包括虚线和带待确认标签的箭头）。原文未规定顺序时节点可孤立；不制作假定合流、补审或错误处理路径。uncertainties是原文待确认，不等于业务已被阻断；优先级HIGH/MEDIUM/LOW表示建议核对优先级而非禁止业务执行。checks仅列建议检查，不宣称已测试。若对应内容确实不存在用空数组；不得伪造事实、节点或检查结果。材料覆盖范围、角色职责、对象、状态、数据关系、规则边界与例外均放入同一个模型。保持精炼，允许多个事实共用真实引用，不增加无意义字段。
            """;
    private EvidenceModel(){}
    record Fact(String id,String kind,String text,String source,String quote,String location){}
    record Node(String id,String label,List<String> factIds){}
    record Relation(String id,String kind,String from,String to,String label,String status,List<String> factIds,String gapId){}
    record Gap(String id,String question,List<String> factIds,String impact,String priority,String owner,String nextStep){}
    record Check(String question,List<String> factIds,List<String> gapIds){}
    record Model(String schema,String scope,List<Fact> facts,List<Node> nodes,List<Relation> relationships,List<Gap> uncertainties,List<Check> checks){}
    record Span(String id,String text){}
    /** Deterministically numbered, contiguous source excerpts. All text stays
     * within its original source; no LLM-generated citations. */
    static List<Span> spans(String raw,ObjectMapper json){
        var chunks=new ArrayList<String>();
        try{var tree=json.readTree(raw);if(tree!=null&&tree.isObject()&&tree.path("chunks").isArray())for(var c:tree.path("chunks"))chunks.add(c.path("text").asText());}catch(RuntimeException ignored){}
        if(chunks.isEmpty())chunks.add(raw);
        var result=new ArrayList<Span>();
        for(var chunk:chunks){
            // Keep nearby lines together, so one reference can support a full
            // rule spanning a line break. The exact substring is preserved.
            int start=0;while(start<chunk.length()){
                int end=Math.min(start+240,chunk.length());
                if(end<chunk.length()){
                    int boundary=chunk.lastIndexOf('\n',end-1);
                    if(boundary>=start+80)end=boundary+1;
                    else for(int i=end-1;i>=start+80;i--)if("。；！？;!?".indexOf(chunk.charAt(i))>=0){end=i+1;break;}
                }
                var excerpt=chunk.substring(start,end).strip();if(normalize(excerpt).length()>=4)result.add(new Span(String.format(Locale.ROOT,"@E%04d",result.size()+1),excerpt));
                start=end;
            }
        }
        // Append contextual evidence windows without changing existing IDs.
        // Facts that cross a source split can cite their full actual sentence.
        int originalCount=result.size();
        for(int i=0;i+1<originalCount;i++){
            var a=result.get(i).text();var b=result.get(i+1).text();
            // Only use a contiguous substring of the same original chunk.
            for(var chunk:chunks){
                int start=chunk.indexOf(a);
                if(start<0)continue;
                int next=chunk.indexOf(b,start+a.length());
                if(next<0||next-(start+a.length())>16)continue;
                var combined=chunk.substring(start,next+b.length()).strip();
                if(combined.length()<=600)result.add(new Span(String.format(Locale.ROOT,"@E%04d",result.size()+1),combined));
                break;
            }
        }
        return result;
    }
    static String catalog(String raw,ObjectMapper json){var b=new StringBuilder();for(var span:spans(raw,json))b.append(span.id()).append("\n").append(span.text()).append("\n\n");return b.toString();}
    static final String CATALOG_INSTRUCTION="\n运行时原文输入已经被程序切分并编号。facts.source 使用 source_evidence_N；facts.quote 必须复制该来源中的证据片段编号（如 @E0001），不要手抄引文、不要自行生成编号。每项事实要被该片段确切支持，必要时拆成多个事实。程序自动回填真实引文及位置。已验收的原文引文可原样保留。";
    static final String PATCH_INSTRUCTION="\n不要重新输出整个模型。仅返回JSON对象 {\"edits\":[{\"collection\":\"relationships\",\"id\":\"R01\",\"record\":{完整修订后的R01记录}}]}。collections为facts,nodes,relationships,uncertainties；id必须为对应编号，record必须含相同id；新增缺口或节点可指定新编号，原有记录只可修改验收意见明确涉及的编号。删除错误记录使用 {\"collection\":\"relationships\",\"id\":\"R01\",\"remove\":true}，且不能产生悬空引用。若修订范围或推演场景，用 {\"collection\":\"scope\",\"record\":\"新范围\"} 或 {\"collection\":\"checks\",\"record\":[完整核验场景列表]}。引用证据用实际片段编号，所有未编辑记录由程序原样保留。请实际处理每项阻断，对缺少原文方向支持的关系改UNKNOWN，对明确的条件分支修正对应节点或关系标签。";
    static Model validate(Object data,Map<String,String> sources,ObjectMapper json){
        final Model m;
        try{m=json.convertValue(data,Model.class);}catch(RuntimeException e){throw new IllegalArgumentException("共享模型字段或类型不符合契约",e);}
        if(m==null||!"evidence-model-v1".equals(m.schema()))throw new IllegalArgumentException("共享模型缺少 schema=evidence-model-v1");
        require(m.scope(),"scope",4000);size(m.facts(),1,200,"facts");size(m.nodes(),0,150,"nodes");size(m.relationships(),0,250,"relationships");size(m.uncertainties(),0,150,"uncertainties");size(m.checks(),0,100,"checks");
        var facts=new LinkedHashSet<String>();var nodes=new LinkedHashSet<String>();var gaps=new LinkedHashSet<String>();var relations=new LinkedHashSet<String>();
        var evidence=new HashMap<String,String>();var catalogs=new HashMap<String,Map<String,String>>();if(sources!=null)sources.forEach((k,v)->{evidence.put(k,normalize(sourceBody(v,json)));var items=new HashMap<String,String>();for(var span:spans(v,json))items.put(span.id(),span.text());catalogs.put(k,items);});
        var verifiedFacts=new ArrayList<Fact>();
        for(var f:m.facts()){
            if(f==null)throw new IllegalArgumentException("空事实");id(f.id(),"F",facts);one(f.kind(),Set.of("OBJECT","ROLE","RULE","STATE","DATA","EVENT","OTHER"),f.id());
            require(f.text(),f.id()+" text",1800);require(f.source(),f.id()+" source",80);require(f.quote(),f.id()+" quote",1200);if(sources==null)require(f.location(),f.id()+" location",180);
            String quote=f.quote();if(sources!=null&&quote.matches("@E[0-9]{4,}")){
                quote=catalogs.getOrDefault(f.source(),Map.of()).get(quote);
                if(quote==null)throw new IllegalArgumentException(f.id()+" 证据片段编号不存在："+f.quote());
            }
            if(normalize(quote).length()<4)throw new IllegalArgumentException(f.id()+" 原文引文过短，不能作为可靠定位");
            if(!f.source().matches("source_evidence_[0-9]{1,2}"))throw new IllegalArgumentException(f.id()+" 来源别名无效");
            if(sources!=null&&(!evidence.containsKey(f.source())||!evidence.get(f.source()).contains(normalize(quote))))throw new IllegalArgumentException(f.id()+" 引文未在实际来源 "+f.source()+" 定位到，请使用实际证据片段编号");
            var checked=new Fact(f.id(),f.kind(),f.text(),f.source(),quote,f.location());
            if(sources!=null)checked=new Fact(f.id(),f.kind(),f.text(),f.source(),quote,locate(checked,sources.get(f.source()),json));
            verifiedFacts.add(checked);
        }
        for(var n:m.nodes()){if(n==null)throw new IllegalArgumentException("空流程节点");id(n.id(),"N",nodes);require(n.label(),n.id()+" label",180);refs(n.factIds(),facts,true,n.id());}
        var verifiedGaps=new ArrayList<Gap>();
        for(var g:m.uncertainties()){
            if(g==null)throw new IllegalArgumentException("空待确认事项");id(g.id(),"G",gaps);require(g.question(),g.id()+" question",1000);refs(g.factIds(),facts,false,g.id());
            // Business question and referenced facts are mandatory. These
            // optional planning hints are not source-backed business rules.
            // Missing/overlong advisory metadata must not discard an otherwise
            // valid model or trigger a complete re-generation.
            var priority=Set.of("HIGH","MEDIUM","LOW").contains(Objects.toString(g.priority(),""))?g.priority():"MEDIUM";
            verifiedGaps.add(new Gap(g.id(),g.question(),g.factIds(),advisory(g.impact(),"影响待业务确认",1000),priority,
                    advisory(g.owner(),"待确认责任人",150),advisory(g.nextStep(),"向相关业务负责人核实该待确认问题",1000)));
        }
        var entities=new HashSet<String>(facts);entities.addAll(nodes);
        for(var r:m.relationships()){
            if(r==null)throw new IllegalArgumentException("空关系");id(r.id(),"R",relations);one(r.kind(),Set.of("FLOW","ASSOCIATION"),r.id());one(r.status(),Set.of("EXPLICIT","UNKNOWN"),r.id());require(r.label(),r.id()+" label",300);
            var endpoints="FLOW".equals(r.kind())?nodes:entities;
            if(!endpoints.contains(r.from())||!endpoints.contains(r.to()))throw new IllegalArgumentException(r.id()+" 引用未知端点");
            boolean known="EXPLICIT".equals(r.status());refs(r.factIds(),facts,known,r.id());
            if(known&&r.gapId()!=null&&!r.gapId().isBlank()||!known&&!gaps.contains(r.gapId()))throw new IllegalArgumentException(r.id()+" 关系确定性与待确认编号不一致");
        }
        for(var c:m.checks()){if(c==null)throw new IllegalArgumentException("空核验场景");require(c.question(),"check question",1000);refs(c.factIds(),facts,false,"check");refs(c.gapIds(),gaps,false,"check");if(c.factIds().isEmpty()&&c.gapIds().isEmpty())throw new IllegalArgumentException("核验场景必须引用事实或待确认项");}
        return new Model(m.schema(),m.scope(),List.copyOf(verifiedFacts),m.nodes(),m.relationships(),List.copyOf(verifiedGaps),m.checks());
    }
    static Map<String,String> sourceTexts(Map<String,String> texts){var out=new LinkedHashMap<String,String>();texts.values().forEach(v->out.put("source_evidence_"+out.size(),v));return out;}
    static Model applyPatch(String original,String response,List<ArtifactQualityGate.Finding> findings,Map<String,String> sources,ObjectMapper json){
        var prior=json.readValue(original,new tools.jackson.core.type.TypeReference<Map<String,Object>>(){});
        var patch=json.readValue(response,new tools.jackson.core.type.TypeReference<Map<String,Object>>(){});
        if(!patch.keySet().equals(Set.of("edits"))||!(patch.get("edits") instanceof List<?> edits)||edits.isEmpty()||edits.size()>80)throw new IllegalArgumentException("共享模型修订需要非空edits清单");
        var allowed=new HashSet<String>();var text=new StringBuilder();
        for(var finding:findings){text.append(finding.issue()).append('\n').append(finding.revision()).append('\n').append(finding.observed()).append('\n');}
        var matcher=java.util.regex.Pattern.compile("(?<![A-Za-z0-9])(?:F|N|R|G)[0-9]{1,5}(?![A-Za-z0-9])").matcher(text);while(matcher.find())allowed.add(matcher.group());
        // A review may explicitly identify an inclusive ID range. Resolve
        // it only against existing records, never invent intermediate IDs.
        var ranges=java.util.regex.Pattern.compile("(?<![A-Za-z0-9])([FNRG])([0-9]{1,5})\\s*[-–—~至]\\s*\\1([0-9]{1,5})(?![A-Za-z0-9])").matcher(text);
        while(ranges.find()){
            var prefix=ranges.group(1);int from=Integer.parseInt(ranges.group(2)),to=Integer.parseInt(ranges.group(3));
            if(to<from||to-from>250)continue;
            for(var collection:List.of("facts","nodes","relationships","uncertainties"))if(prior.get(collection) instanceof List<?> records)
                for(var raw:records)if(raw instanceof Map<?,?> row&&row.get("id") instanceof String id&&id.matches(prefix+"[0-9]{1,5}")){
                    int n=Integer.parseInt(id.substring(1));if(n>=from&&n<=to)allowed.add(id);
                }
        }
        var touched=new HashSet<String>();int applied=0;var skipped=new ArrayList<String>();
        for(var raw:edits){
            if(!(raw instanceof Map<?,?> edit)||!(edit.get("collection") instanceof String collection)||!Set.of("collection","id","record","remove").containsAll(edit.keySet()))throw new IllegalArgumentException("模型修订项格式无效");
            if("scope".equals(collection)||"checks".equals(collection)){
                if(!touched.add(collection)||!text.toString().matches("(?s).*(范围|场景|核验|scope|checks).*"))throw new IllegalArgumentException("未要求修改范围或核验场景");
                if(!edit.containsKey("record"))throw new IllegalArgumentException("缺少替换记录");prior.put(collection,edit.get("record"));applied++;continue;
            }
            var prefix=Map.of("facts","F","nodes","N","relationships","R","uncertainties","G").get(collection);
            if(prefix==null||!(edit.get("id") instanceof String id)||!id.matches(prefix+"[0-9]{1,5}")||!touched.add(collection+":"+id))throw new IllegalArgumentException("模型修订编号无效或重复");
            if(!(prior.get(collection) instanceof List<?> records))throw new IllegalArgumentException("模型集合不存在");
            var updated=new ArrayList<Object>(records);int index=-1;
            for(int i=0;i<updated.size();i++)if(updated.get(i) instanceof Map<?,?> row&&id.equals(row.get("id"))){index=i;break;}
            if(index>=0&&!allowed.contains(id)){skipped.add(id);continue;}
            if(Boolean.TRUE.equals(edit.get("remove"))){if(index<0||edit.containsKey("record"))throw new IllegalArgumentException("删除记录无效："+id);updated.remove(index);}
            else{
                if(!(edit.get("record") instanceof Map<?,?> row)||!id.equals(row.get("id")))throw new IllegalArgumentException("修订记录编号不匹配："+id);
                Object replacement=row;
                if("facts".equals(collection)&&sources!=null){
                    // Citation transport belongs to the program. Preserve a
                    // previously verified quote on metadata-only edits; if the
                    // claim changes and the provided quote is invalid, use only
                    // the current finding's actual pinned evidence handle.
                    var fact=new LinkedHashMap<String,Object>();row.forEach((k,v)->fact.put(k.toString(),v));
                    var source=Objects.toString(fact.get("source"),"");var quote=Objects.toString(fact.get("quote"),"");
                    var previous=index>=0&&updated.get(index) instanceof Map<?,?> old?old:Map.of();
                    var rawSource=sources.get(source);
                    boolean valid=rawSource!=null&&(quote.matches("@E[0-9]{4,}")?spans(rawSource,json).stream().anyMatch(span->span.id().equals(quote)):normalize(quote).length()>=4&&normalize(sourceBody(rawSource,json)).contains(normalize(quote)));
                    if(!valid){
                        if(Objects.equals(previous.get("source"),source)&&Objects.equals(previous.get("text"),fact.get("text"))&&previous.get("quote") instanceof String pinned){
                            fact.put("quote",pinned);
                        }else{
                            for(var finding:findings){
                                var observed=Objects.toString(finding.observed(),"");var basis=Objects.toString(finding.basis(),"");
                                if(!observed.matches("(?s)^[a-zA-Z0-9_]+:"+id+"(?: · .*)?$"))continue;
                                var handle=java.util.regex.Pattern.compile("^"+java.util.regex.Pattern.quote(source)+":(@E[0-9]{4,})(?: · .*)?",java.util.regex.Pattern.DOTALL).matcher(basis);
                                if(handle.matches()){fact.put("quote",handle.group(1));break;}
                            }
                        }
                    }
                    replacement=fact;
                }
                if(index<0)updated.add(replacement);else updated.set(index,replacement);
            }
            prior.put(collection,updated);applied++;
        }
        if(applied==0)throw new IllegalArgumentException("修订涉及未被验收意见指出的原记录："+String.join(",",skipped)+"，必须保留");
        return validate(prior,sources,json);
    }
    private static String sourceBody(String v,ObjectMapper json){try{var n=json.readTree(v);if(n!=null&&n.isObject()&&n.path("chunks").isArray()){var out=new StringBuilder();for(var c:n.path("chunks"))out.append(c.path("text").asText()).append('\n');return out.toString();}}catch(RuntimeException ignored){}return v;}
    /** Re-derive displayed location from the exact worker source rather than the model's claimed page. */
    static String locate(Fact fact,String source,ObjectMapper json){
        if(source==null)return fact.location();
        var segments=new ArrayList<String>();var locations=new ArrayList<String>();
        try{
            var n=json.readTree(source);
            if(n!=null&&n.isObject()&&n.path("chunks").isArray())for(var c:n.path("chunks")){
                segments.add(normalize(c.path("text").asText()));var page=c.path("location").path("page").asText("");
                locations.add((page.isBlank()?"":"第 "+page+" 页 · ")+"文本片段 "+segments.size());
            }
        }catch(RuntimeException ignored){}
        if(segments.isEmpty())for(var line:source.split("\\R",-1)){segments.add(normalize(line));locations.add("原文第 "+segments.size()+" 行");}
        var combined=String.join("",segments);var needle=normalize(fact.quote());int start=combined.indexOf(needle);
        if(start<0)throw new IllegalArgumentException(fact.id()+" 原文引文未定位");
        // Multiple identical quotations are legitimate; report the first actual match.
        int offset=0,first=-1,last=-1;for(int i=0;i<segments.size();i++){int end=offset+segments.get(i).length();if(first<0&&start<end)first=i;if(first>=0&&start+needle.length()<=end){last=i;break;}offset=end;}
        if(first<0||last<0)throw new IllegalArgumentException(fact.id()+" 原文位置未定位");
        return locations.get(first)+(first==last?"":" 至 "+locations.get(last));
    }
    private static String normalize(String v){return Normalizer.normalize(v,Normalizer.Form.NFKC).replaceAll("[\\s\\p{Z}]","");}
    private static String advisory(String value,String fallback,int limit){return value==null||value.isBlank()?fallback:value.length()>limit?value.substring(0,limit):value;}
    private static void require(String value,String name,int max){if(value==null||value.isBlank()||value.length()>max)throw new IllegalArgumentException(name+" 缺失或过长");}
    private static void size(List<?> a,int min,int max,String name){if(a==null||a.size()<min||a.size()>max)throw new IllegalArgumentException(name+" 数量无效");}
    private static void id(String id,String prefix,Set<String> known){if(id==null||!id.matches(prefix+"[0-9]{1,5}")||!known.add(id))throw new IllegalArgumentException("共享模型编号无效或重复："+id);}
    private static void one(String value,Set<String> allowed,String name){if(!allowed.contains(value==null?"":value))throw new IllegalArgumentException(name+" 分类无效");}
    private static void refs(List<String> ids,Set<String> known,boolean required,String label){if(ids==null||(required&&ids.isEmpty())||ids.size()>30||!known.containsAll(ids)||new HashSet<>(ids).size()!=ids.size())throw new IllegalArgumentException(label+" 引用无效");}
    // Render text as inert Markdown, never interpret model-provided syntax as Mermaid or HTML.
    private static String md(String s){return Objects.toString(s,"").replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("|","&#124;").replace("`","&#96;").replace("\r"," ").replace("\n"," ");}
    private static String label(String s){return md(s).replace("\"","&quot;").replace("[","（").replace("]","）").replace("{","（").replace("}","）");}
    private static String ids(List<String> s){return String.join("、",s);}
    private static void heading(StringBuilder b,String title){b.append("\n## ").append(title).append("\n\n");}
    static String render(Model m,String view,String title,Map<String,String> sources){
        return render(m,view,title,sources,Map.of());
    }
    static String render(Model m,String view,String title,Map<String,String> sources,Map<String,String> locations){
        if(!VIEWS.contains(view))throw new IllegalArgumentException("未知结构化成果视图");
        var b=new StringBuilder("# ").append(md(title.replaceFirst("(?i)\\.md$",""))).append("\n\n").append(md(m.scope())).append("\n\n");
        if("FLOW".equals(view)){
            b.append("仅绘制原文明确的流程连接；未明确的关系在下方单列，不用箭头推定顺序。\n\n```mermaid\nflowchart TD\n");
            if(m.nodes().isEmpty())b.append("    NOFLOW[\"原文未提供可确认的流程节点\"]\n");
            for(var n:m.nodes())b.append("    ").append(n.id()).append("[\"").append(label(n.id()+" "+n.label())).append("\"]\n");
            for(var r:m.relationships())if("FLOW".equals(r.kind())&&"EXPLICIT".equals(r.status()))b.append("    ").append(r.from()).append(" -->|\"").append(label(r.id()+" "+r.label())).append("\"| ").append(r.to()).append('\n');
            b.append("```\n");heading(b,"节点与依据");for(var n:m.nodes())b.append("- ").append(n.id()).append("：").append(md(n.label())).append("（").append(ids(n.factIds())).append("）\n");
            heading(b,"已确认流程关系");for(var r:m.relationships())if("FLOW".equals(r.kind())&&"EXPLICIT".equals(r.status()))b.append("- ").append(r.id()).append("：").append(r.from()).append(" → ").append(r.to()).append("；").append(md(r.label())).append("（").append(ids(r.factIds())).append("）\n");
        }else if("GAPS".equals(view)){
            heading(b,"待确认事项（不是已证明的业务阻断）");if(m.uncertainties().isEmpty())b.append("当前模型未识别待确认项；仅限上述资料覆盖范围。\n");
            for(var g:m.uncertainties())b.append("### ").append(g.id()).append(" · ").append(md(g.question())).append("\n\n- 状态：待确认；建议核对优先级：").append(Map.of("HIGH","高","MEDIUM","中","LOW","低").get(g.priority())).append("\n- 影响：").append(md(g.impact())).append("\n- 关联事实：").append(ids(g.factIds())).append("\n- 建议确认对象：").append(md(g.owner())).append("\n- 建议下一步：").append(md(g.nextStep())).append("\n\n");
        }else{
            heading(b,"业务对象、角色、职责、规则、状态及数据");for(var f:m.facts())b.append("- **").append(f.id()).append("** [").append(Map.of("OBJECT","对象","ROLE","角色职责","RULE","规则","STATE","状态","DATA","数据","EVENT","事件","OTHER","其他").get(f.kind())).append("] ").append(md(f.text())).append('\n');
            heading(b,"业务流程节点与明确关系");for(var n:m.nodes())b.append("- ").append(n.id()).append("：").append(md(n.label())).append("（").append(ids(n.factIds())).append("）\n");for(var r:m.relationships())if("EXPLICIT".equals(r.status()))b.append("- ").append(r.id()).append("：").append(r.from()).append(" / ").append(r.to()).append("；").append(md(r.label())).append("（").append(ids(r.factIds())).append("）\n");
            heading(b,"建议核验场景（未执行）");for(var c:m.checks())b.append("- ").append(md(c.question())).append("；事实：").append(ids(c.factIds())).append("；待确认：").append(ids(c.gapIds())).append('\n');
            heading(b,"待确认事项及建议");for(var g:m.uncertainties())b.append("- ").append(g.id()).append("：").append(md(g.question())).append("；").append(md(g.nextStep())).append('\n');
        }
        // A relation with unknown semantics is never an arrow or affirmative rule.
        heading(b,"未明确关系（不推定方向或执行顺序）");for(var r:m.relationships())if("UNKNOWN".equals(r.status()))b.append("- ").append(r.id()).append("：涉及 ").append(r.from()).append("、").append(r.to()).append("；").append(md(r.label())).append("；待确认 ").append(r.gapId()).append('\n');
        heading(b,"原文依据索引");for(var f:m.facts())b.append("- ").append(f.id()).append("：").append(md(f.text())).append("；来源 ").append(md(sources.getOrDefault(f.source(),f.source()))).append(" · ").append(md(locations.getOrDefault(f.id(),f.location()))).append("：『").append(md(f.quote())).append("』\n");
        return b.toString();
    }
}
