package com.finflow.studio.business;

import com.finflow.studio.project.ProjectService;
import com.finflow.studio.assistant.ModelSecretStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.bind.annotation.*;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;

/** Project-scoped record connections with durable operation claims and read-back verification. */
@Service
public class BusinessConnections {
 private final TaskCliConnector cli;
 private final JdbcClient jdbc;private final ProjectService projects;private final ObjectMapper json;private final ModelSecretStore secrets;private final TransactionTemplate tx;private final Set<String> origins;
 private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
 public BusinessConnections(TaskCliConnector cli,JdbcClient jdbc,ProjectService projects,ObjectMapper json,ModelSecretStore secrets,org.springframework.transaction.PlatformTransactionManager manager,@Value("${finflow.connectors.allowed-origins:${FINFLOW_CONNECTOR_ALLOWED_ORIGINS:}}") String origins){this.cli=cli;this.jdbc=jdbc;this.projects=projects;this.json=json;this.secrets=secrets;this.tx=new TransactionTemplate(manager);this.origins=new HashSet<>(Arrays.asList(origins.split(",")));}
 public record Connection(String key,String title,String baseUrl,List<String> writeFields,boolean enabled){}
 public record Configure(String key,String title,String baseUrl,String token,List<String> writeFields){}
 public record Update(String recordId,String expectedRevision,String operationKey,Map<String,Object> changes){}
 public record Operation(String id,String key,String recordId,String status,Object result,String error,Instant updatedAt){}
 private record PrivateConnection(String id,String base,String cipher,List<String> fields,boolean enabled){}
 private URI base(String url){
  URI u;try{u=URI.create(url);}catch(Exception e){throw new IllegalArgumentException("接口网址无效");}
  String origin=u.getScheme()+"://"+u.getRawAuthority();
  if(u.getHost()==null||u.getUserInfo()!=null||u.getQuery()!=null||u.getFragment()!=null||u.getPath().contains("..")||u.getRawPath().contains("%")||!Set.of("http","https").contains(u.getScheme())||!origins.contains(origin))throw new IllegalArgumentException("接口地址不在服务器允许的连接来源中，请配置FINFLOW_CONNECTOR_ALLOWED_ORIGINS");
  if(u.getScheme().equals("http")&&!Set.of("localhost","127.0.0.1","[::1]","::1").contains(u.getHost()))throw new IllegalArgumentException("远程接口必须使用HTTPS");
  return u;
 }
 @SuppressWarnings("unchecked") private PrivateConnection get(String project,String key){projects.get(project);return jdbc.sql("select * from business_connection where project_id=:p and connection_key=:k").param("p",project).param("k",key).query((r,n)->new PrivateConnection(r.getString("id"),r.getString("base_url"),r.getString("token_cipher"),json.readValue(r.getString("write_fields_json"),List.class),r.getBoolean("enabled"))).optional().orElseThrow(()->new IllegalArgumentException("外部连接不存在"));}
 @SuppressWarnings("unchecked") public List<Connection> list(String project){projects.get(project);return jdbc.sql("select * from business_connection where project_id=:p order by created_at").param("p",project).query((r,n)->new Connection(r.getString("connection_key"),r.getString("title"),r.getString("base_url"),json.readValue(r.getString("write_fields_json"),List.class),r.getBoolean("enabled"))).list();}
 public Connection configure(String project,Configure body){projects.get(project);BusinessService.key(body.key());BusinessService.text(body.title(),"连接名称",200);if(body.token()!=null&&(body.token().length()>10000||body.token().contains("\n")||body.token().contains("\r")))throw new IllegalArgumentException("令牌无效");if(body.writeFields()==null||body.writeFields().size()>50)throw new IllegalArgumentException("必须明确声明允许写入的字段；空列表表示只读");body.writeFields().forEach(BusinessService::key);
  if(body.baseUrl()!=null && body.baseUrl().startsWith(TaskCliConnector.PREFIX)){
   cli.authorize(project,body.baseUrl(),body.writeFields());
   if(body.token()!=null && !body.token().isBlank())throw new IllegalArgumentException("任务连接凭据由服务器管理");
  }else base(body.baseUrl());
  return tx.execute(status->{jdbc.sql("select id from project where id=:p for update").param("p",project).query(String.class).single();if(list(project).stream().anyMatch(c->c.key().equals(body.key())))throw new IllegalStateException("连接身份已存在，请新建连接变更范围或单独更新凭据");String url=body.baseUrl().replaceAll("/+$","");jdbc.sql("insert into business_connection(id,project_id,connection_key,title,base_url,token_cipher,write_fields_json,enabled,created_at) values(:id,:p,:k,:t,:url,:token,:fields,true,:now)").param("id",UUID.randomUUID().toString()).param("p",project).param("k",body.key()).param("t",body.title()).param("url",url).param("token",body.token()==null||body.token().isBlank()?"":secrets.encrypt(body.token())).param("fields",json.writeValueAsString(body.writeFields())).param("now",Instant.now()).update();return new Connection(body.key(),body.title(),url,body.writeFields(),true);});
 }
 public void enabled(String project,String key,boolean enabled){var c=get(project,key);jdbc.sql("update business_connection set enabled=:e where id=:id").param("e",enabled).param("id",c.id()).update();}
 public void rotate(String project,String key,String token){var c=get(project,key);if(c.base().startsWith(TaskCliConnector.PREFIX))throw new IllegalArgumentException("任务连接凭据由服务器管理");BusinessService.text(token,"令牌",10000);if(token.contains("\n")||token.contains("\r"))throw new IllegalArgumentException("令牌无效");jdbc.sql("update business_connection set token_cipher=:v where id=:id").param("id",c.id()).param("v",secrets.encrypt(token)).update();}
 private static String segment(String s){return URLEncoder.encode(s,StandardCharsets.UTF_8).replace("+","%20");}
 private record Response(int code,Map<String,Object> body){}
 @SuppressWarnings("unchecked") private Response call(PrivateConnection c,String method,String path,Object body,Map<String,String> headers){
  if(!c.enabled())throw new IllegalStateException("外部连接已停用");base(c.base());
  var builder=HttpRequest.newBuilder(URI.create(c.base()+path)).timeout(Duration.ofSeconds(30)).header("Accept","application/json");
  if(!c.cipher().isBlank())builder.header("Authorization","Bearer "+secrets.decrypt(c.cipher()));headers.forEach(builder::header);
  builder.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body),StandardCharsets.UTF_8));if(body!=null)builder.header("Content-Type","application/json");
  try{
   // Bound both streaming memory and total read time (headers alone are not sufficient).
   java.net.http.HttpResponse.BodyHandler<byte[]> handler = info -> new java.net.http.HttpResponse.BodySubscriber<>() {
    private final java.util.concurrent.CompletableFuture<byte[]> done=new java.util.concurrent.CompletableFuture<>();
    private final java.io.ByteArrayOutputStream buffer=new java.io.ByteArrayOutputStream();
    private java.util.concurrent.Flow.Subscription subscription;
    public java.util.concurrent.CompletionStage<byte[]> getBody(){return done;}
    public void onSubscribe(java.util.concurrent.Flow.Subscription s){subscription=s;s.request(1);}
    public void onNext(List<java.nio.ByteBuffer> parts){for(var part:parts){if(buffer.size()+part.remaining()>2000000){subscription.cancel();done.completeExceptionally(new IllegalStateException("外部响应超过2MB"));return;}byte[] chunk=new byte[part.remaining()];part.get(chunk);buffer.writeBytes(chunk);}subscription.request(1);}
    public void onError(Throwable e){done.completeExceptionally(e);}
    public void onComplete(){done.complete(buffer.toByteArray());}
   };
   var pending=http.sendAsync(builder.build(),handler);
   HttpResponse<byte[]> response;
   try{response=pending.get(35,java.util.concurrent.TimeUnit.SECONDS);}catch(Exception e){pending.cancel(true);throw e;}
   if(response.statusCode()<200||response.statusCode()>=300)return new Response(response.statusCode(),Map.of());
   return new Response(response.statusCode(),json.readValue(new String(response.body(),StandardCharsets.UTF_8),Map.class));
  }
  catch(InterruptedException e){Thread.currentThread().interrupt();throw new IllegalStateException("外部请求中断，需要核验结果");}catch(Exception e){throw new IllegalStateException("外部请求未取得可靠响应，需要核验结果");}
 }
 private Map<String,Object> record(String project,PrivateConnection c,String id){
  BusinessService.text(id,"外部记录ID",200);
  if(!c.enabled())throw new IllegalStateException("外部连接已停用");
  var response=c.base().startsWith(TaskCliConnector.PREFIX) ? new Response(200,cli.read(project,c.base(),id)) : call(c,"GET","/records/"+segment(id),null,Map.of());if(response.code()!=200)throw new IllegalStateException("外部读取失败（HTTP "+response.code()+"），请检查连接授权");var r=response.body();if(!id.equals(r.get("id"))||!(r.get("revision") instanceof String)||!(r.get("values") instanceof Map))throw new IllegalStateException("外部记录不符合record-http-v1契约");return r;}
 public Map<String,Object> read(String project,String key,String id){return record(project,get(project,key),id);}
 public Map<String,Object> sourcePage(String project,String key,String cursor){var c=get(project,key);if(cursor==null||cursor.length()>2000)throw new IllegalArgumentException("获取游标无效");if(!c.enabled())throw new IllegalStateException("外部连接已停用");
  var r=c.base().startsWith(TaskCliConnector.PREFIX) ? new Response(200,cli.list(project,c.base(),cursor)) : call(c,"GET","/sources?cursor="+segment(cursor),null,Map.of());if(r.code()!=200||!(r.body().get("items") instanceof List<?> items)||items.size()>100||!(r.body().get("nextCursor") instanceof String))throw new IllegalStateException("来源需返回最多100项items与nextCursor");return r.body();}
 public List<Operation> operations(String project,String key){var c=get(project,key);return jdbc.sql("select * from business_external_operation where connection_id=:c order by created_at desc limit 100").param("c",c.id()).query(this::mapOperation).list();}
 private Operation mapOperation(java.sql.ResultSet r,int n)throws java.sql.SQLException{return new Operation(r.getString("id"),r.getString("operation_key"),r.getString("record_id"),r.getString("status"),json.readValue(r.getString("result_json"),Object.class),r.getString("error"),r.getTimestamp("updated_at").toInstant());}
 private Operation operation(String id){return jdbc.sql("select * from business_external_operation where id=:id").param("id",id).query(this::mapOperation).single();}
 private void result(String id,String status,Object result,String error){jdbc.sql("update business_external_operation set status=:s,result_json=:r,error=:e,updated_at=:now where id=:id").param("s",status).param("r",json.writeValueAsString(result)).param("e",error).param("now",Instant.now()).param("id",id).update();}
 public Operation update(String project,String key,Update request){
  var c=get(project,key);BusinessService.text(request.operationKey(),"操作编号",200);if(!request.operationKey().matches("[A-Za-z0-9._:-]{1,200}"))throw new IllegalArgumentException("操作编号格式无效");BusinessService.text(request.recordId(),"记录ID",200);BusinessService.text(request.expectedRevision(),"预期版本",200);
  if(request.expectedRevision().contains("\r")||request.expectedRevision().contains("\n"))throw new IllegalArgumentException("版本无效");
  if(request.changes()==null||request.changes().isEmpty()||!c.fields().containsAll(request.changes().keySet())||json.writeValueAsString(request.changes()).length()>100000)throw new IllegalArgumentException("修改字段超出连接授权范围或内容过大");
  if(!c.enabled())throw new IllegalStateException("外部连接已停用");
  if(c.base().startsWith(TaskCliConnector.PREFIX))cli.authorize(project,c.base(),request.changes().keySet());
  String encoded=json.writeValueAsString(request),hash=BusinessService.hash(encoded);
  var claimed=tx.execute(status->{jdbc.sql("select id from business_connection where id=:id for update").param("id",c.id()).query(String.class).single();var existing=jdbc.sql("select id,request_hash from business_external_operation where connection_id=:c and operation_key=:k").param("c",c.id()).param("k",request.operationKey()).query((r,n)->Map.entry(r.getString(1),r.getString(2))).optional();if(existing.isPresent()){if(!hash.equals(existing.get().getValue()))throw new IllegalStateException("同一操作编号包含不同变更");return Map.entry(existing.get().getKey(),false);}var id=UUID.randomUUID().toString();jdbc.sql("insert into business_external_operation(id,connection_id,operation_key,record_id,request_hash,status,request_json,created_at,updated_at) values(:id,:c,:k,:r,:h,'PREPARED',:body,:now,:now)").param("id",id).param("c",c.id()).param("k",request.operationKey()).param("r",request.recordId()).param("h",hash).param("body",encoded).param("now",Instant.now()).update();return Map.entry(id,true);});
  String id=claimed.getKey();if(!claimed.getValue())return operation(id); // No automatic resubmission, even if the prior worker disappeared.
  try{
   var current=record(project,c,request.recordId());if(!request.expectedRevision().equals(current.get("revision"))){result(id,"CONFLICT",current,"目标已被修改，请重新核对");return operation(id);}
   // Persist intent before network I/O; any subsequent uncertainty must be verified, never retried as a new write.
   result(id,"SUBMITTING",Map.of(),"");
   var target=get(project,key);
   if(!target.enabled())throw new IllegalStateException("外部连接已停用");
   var response=target.base().startsWith(TaskCliConnector.PREFIX)
       ? new Response(cli.update(project,target.base(),request),Map.of())
       : call(target,"PATCH","/records/"+segment(request.recordId()),Map.of("changes",request.changes()),Map.of("If-Match",request.expectedRevision(),"Idempotency-Key",request.operationKey()));
   if(response.code()==409||response.code()==412){result(id,"CONFLICT",Map.of(),"目标版本冲突");return operation(id);}
   if(Set.of(400,401,403,404,422).contains(response.code())){result(id,"REJECTED",Map.of(),"操作被拒绝（HTTP "+response.code()+"）");return operation(id);}
   if(response.code()<200 || response.code()>=300)throw new IllegalStateException("操作响应不明确");
   return verify(project,key,id);
  }catch(Exception e){result(id,"UNKNOWN",Map.of(),"尚未核实目标结果，请使用核验操作；不会自动重提");return operation(id);}
 }
 @SuppressWarnings("unchecked") public Operation verify(String project,String key,String id){
  var c=get(project,key);var found=jdbc.sql("select request_json from business_external_operation where connection_id=:c and id=:id").param("c",c.id()).param("id",id).query(String.class).optional().orElseThrow(()->new IllegalArgumentException("操作记录不存在"));
  var before=operation(id);if(Set.of("VERIFIED","CONFLICT","REJECTED").contains(before.status()))return before;
  var request=json.readValue(found,Update.class);
  try{var actual=record(project,c,request.recordId());var values=(Map<String,Object>)actual.get("values");boolean matches=request.changes().entrySet().stream().allMatch(e->values.containsKey(e.getKey()) && json.valueToTree(e.getValue()).equals(json.valueToTree(values.get(e.getKey()))));result(id,matches?"VERIFIED":"UNKNOWN",actual,matches?"":"当前字段与预期变更不一致，需人工核对；不自动重提");}
  catch(Exception e){result(id,"UNKNOWN",Map.of(),"无法核验目标记录，请检查连接后再次核验");}return operation(id);
 }
 @RestController @RequestMapping("/api/projects/{project}/business/connections") public static class Controller {
  private final BusinessConnections c;public Controller(BusinessConnections c){this.c=c;}
  @GetMapping public Object list(@PathVariable String project){return c.list(project);}
  @PostMapping public Object create(@PathVariable String project,@RequestBody Configure body){return c.configure(project,body);}
  public record Toggle(boolean enabled){} public record Token(String token){}
  @PutMapping("/{key}/enabled") public void enabled(@PathVariable String project,@PathVariable String key,@RequestBody Toggle body){c.enabled(project,key,body.enabled());}
  @PutMapping("/{key}/credential") public void rotate(@PathVariable String project,@PathVariable String key,@RequestBody Token body){c.rotate(project,key,body.token());}
  @GetMapping("/{key}/records/{id}") public Object read(@PathVariable String project,@PathVariable String key,@PathVariable String id){return c.read(project,key,id);}
  @PostMapping("/{key}/updates") public Object update(@PathVariable String project,@PathVariable String key,@RequestBody Update body){return c.update(project,key,body);}
  @GetMapping("/{key}/operations") public Object operations(@PathVariable String project,@PathVariable String key){return c.operations(project,key);}
  @PostMapping("/{key}/operations/{id}/verify") public Object verify(@PathVariable String project,@PathVariable String key,@PathVariable String id){return c.verify(project,key,id);}
 }
}
