package com.finflow.studio.assistant;

import com.finflow.studio.knowledge.KnowledgeService;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.*;

/** Scope-bound file transfer. The browser receives no platform path or storage credential. */
final class BrowserAttachmentSupport {
    static final long MAX_FILE=5L*1024*1024, MAX_TOTAL=12L*1024*1024;
    record Ref(String alias,String resourceId,int version) { }
    record Transfer(List<Map<String,Object>> manifest,Map<String,String> payloads) { }

    static List<Ref> parse(Object raw,List<AgentWorkService.Stage> scope) {
        if (raw==null) return List.of();
        if (!(raw instanceof List<?> list) || list.isEmpty() || list.size()>10) throw new IllegalArgumentException("attachment_refs必须包含1至10个项目文件版本");
        var allowed=scope.stream().flatMap(s->s.inputs().stream()).filter(r->!"INTERNAL".equals(r.role())).toList();
        var refs=new ArrayList<Ref>();var aliases=new HashSet<String>();var resources=new HashSet<String>();
        for(Object item:list) {
            if (!(item instanceof Map<?,?> map) || !map.keySet().equals(Set.of("alias","resourceId","version"))
                    || !(map.get("alias") instanceof String alias) || !alias.matches("[A-Za-z][A-Za-z0-9_-]{0,39}")
                    || !(map.get("resourceId") instanceof String id) || id.isBlank()
                    || !(map.get("version") instanceof Number number) || number.doubleValue()!=number.intValue() || number.intValue()<1
                    || !aliases.add(alias) || !resources.add(id))
                throw new IllegalArgumentException("附件需要独立别名、真实资源ID与明确版本；不能使用路径、重复文件或任意参数");
            int version=number.intValue();
            if(allowed.stream().noneMatch(r->id.equals(r.resourceId()) && version==r.version()))
                throw new IllegalArgumentException("附件必须属于本次委派工序已登记的输入文件及版本");
            refs.add(new Ref(alias,id,version));
        }
        return List.copyOf(refs);
    }

    static Transfer prepare(KnowledgeService knowledge,String project,List<Ref> refs) {
        var manifest=new ArrayList<Map<String,Object>>();var payloads=new LinkedHashMap<String,String>();var names=new HashSet<String>();
        long total=0;
        for(var ref:refs) {
            var file=knowledge.get(ref.resourceId());
            if(!project.equals(file.projectId())) throw new IllegalArgumentException("附件不属于当前项目");
            String name=file.name();
            if(name==null || name.isBlank() || name.length()>180 || name.equals(".") || name.equals("..") || name.matches("(?s).*[\\\\/\\p{Cntrl}].*") || !names.add(name))
                throw new IllegalArgumentException("附件文件名无效或重复，请使用不同的正常文件名");
            try {
                var path=knowledge.filePath(ref.resourceId(),ref.version());
                long size=Files.size(path);
                if(size<1 || size>MAX_FILE || total+size>MAX_TOTAL) throw new IllegalArgumentException("附件为空或超过限制：单个5MB，合计12MB");
                byte[] bytes=Files.readAllBytes(path);
                if(bytes.length!=size) throw new IllegalStateException("附件版本内容变化，未启动浏览器操作");
                total+=size;
                String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
                manifest.add(Map.of("alias",ref.alias(),"name",name,"size",size,"sha256",hash));
                payloads.put(ref.alias(),Base64.getEncoder().encodeToString(bytes));
            } catch(java.io.IOException e) {throw new IllegalStateException("附件版本无法读取，未启动浏览器操作",e);}
            catch(java.security.NoSuchAlgorithmException e){throw new IllegalStateException("附件完整性校验不可用",e);}
        }
        return new Transfer(List.copyOf(manifest),Map.copyOf(payloads));
    }
    private BrowserAttachmentSupport() {}
}
