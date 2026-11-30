package com.finflow.studio.business;
import org.springframework.stereotype.Service;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.*;
@Service
public class BusinessSourcePull {
 private final BusinessService business;private final BusinessConnections connections;private final JdbcClient jdbc;private final TransactionTemplate tx;private final ObjectMapper json;
 public BusinessSourcePull(BusinessService business,BusinessConnections connections,JdbcClient jdbc,org.springframework.transaction.PlatformTransactionManager manager,ObjectMapper json){this.business=business;this.connections=connections;this.jdbc=jdbc;this.tx=new TransactionTemplate(manager);this.json=json;}
 private String cursor(String project,String collection,String connection){return jdbc.sql("select cursor_value from business_source_cursor where project_id=:p and collection_key=:k and connection_key=:c").param("p",project).param("k",collection).param("c",connection).query(String.class).optional().orElse("");}
 public Map<String,Object> pull(String project,String collection,String connection){
  // Validate project/collection before making any network request.
  if(business.collections(project).stream().noneMatch(c->c.key().equals(collection)))throw new IllegalArgumentException("请先建立资料系列");
  var before=cursor(project,collection,connection);var page=connections.sourcePage(project,connection,before);
  var items=(List<?>)page.get("items");var next=(String)page.get("nextCursor");if(next.length()>2000)throw new IllegalArgumentException("来源游标过长");
  return tx.execute(status->{
   jdbc.sql("select id from project where id=:p for update").param("p",project).query(String.class).single();
   if(!cursor(project,collection,connection).equals(before))throw new IllegalStateException("资料获取进度已变化，请等待下一轮检查");
   var ids=new ArrayList<String>();boolean waiting=false;
   for(var item:items){if(!(item instanceof Map<?,?> raw)||!(raw.get("ready") instanceof Boolean))throw new IllegalArgumentException("来源记录必须声明ready状态");if(!Boolean.TRUE.equals(raw.get("ready"))){waiting=true;continue;}
    var data=new LinkedHashMap<String,Object>();for(var field:List.of("itemKey","revision","title","content","sourceUrl","happenedAt"))data.put(field,raw.get(field));
    ids.add(business.append(project,collection,json.convertValue(data,BusinessService.Append.class)).id());
   }
   // Do not advance beyond an unfinished transcript. Ready records are deduplicated on the next poll.
   if(!waiting){int changed=jdbc.sql("update business_source_cursor set cursor_value=:v,updated_at=:now where project_id=:p and collection_key=:k and connection_key=:c").param("v",next).param("now",Instant.now()).param("p",project).param("k",collection).param("c",connection).update();if(changed==0)jdbc.sql("insert into business_source_cursor(project_id,collection_key,connection_key,cursor_value,updated_at) values(:p,:k,:c,:v,:now)").param("p",project).param("k",collection).param("c",connection).param("v",next).param("now",Instant.now()).update();}
   return Map.of("revisionIds",ids,"waitingForReady",waiting,"cursorAdvanced",!waiting&&!next.equals(before));
  });
 }
}
