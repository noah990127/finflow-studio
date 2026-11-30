package com.finflow.studio.assistant;
import com.finflow.studio.auth.FixedAccountService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.ObjectMapper;
import java.time.*;
import java.util.*;

@RestController
@RequestMapping("/api/support/metrics")
public class ExperienceMetricsController {
 private final JdbcClient jdbc;private final FixedAccountService accounts;private final ObjectMapper json;
 public ExperienceMetricsController(JdbcClient jdbc,FixedAccountService accounts,ObjectMapper json){this.jdbc=jdbc;this.accounts=accounts;this.json=json;}
 public record Entry(String id,String kind,String status,String error,Instant createdAt,Instant finishedAt){}
 @GetMapping public Map<String,Object> read(){
  accounts.requireAdmin();var since=Instant.now().minusSeconds(7*86400);var rows=new ArrayList<Entry>();
  for(var kind:List.of("assistant","fixed_work"))rows.addAll(jdbc.sql("select id,status,"+(kind.equals("assistant")?"result_summary":"error")+" as problem,created_at,finished_at from "+kind+"_run where created_at>=:since order by created_at desc limit 2001")
   .param("since",since).query((rs,n)->new Entry(rs.getString("id"),kind,rs.getString("status"),rs.getString("problem"),rs.getTimestamp("created_at").toInstant(),rs.getTimestamp("finished_at")==null?null:rs.getTimestamp("finished_at").toInstant())).list());
  var counts=new LinkedHashMap<String,Long>();for(var row:rows)counts.merge(row.status(),1L,Long::sum);
  var durations=rows.stream().filter(r->r.finishedAt()!=null).mapToLong(r->Math.max(0,Duration.between(r.createdAt(),r.finishedAt()).toSeconds())).sorted().toArray();
  var recent=rows.stream().filter(r->Set.of("FAILED","CANCELED").contains(r.status())).sorted(Comparator.comparing(Entry::createdAt).reversed()).limit(10).toList();
  var slow=rows.stream().filter(r->Set.of("QUEUED","RUNNING","WAITING_INPUT","WAITING_CONFIRMATION","CANCEL_REQUESTED").contains(r.status())&&r.createdAt().isBefore(Instant.now().minusSeconds(300))).sorted(Comparator.comparing(Entry::createdAt)).limit(10).toList();
  long input=0,output=0,cached=0;var observed=new HashSet<String>();
  var usage=jdbc.sql("select run_id,payload_json from assistant_event where event_type='agent.usage' and created_at>=:since order by created_at desc limit 10000").param("since",since).query((rs,n)->List.of(rs.getString(1),rs.getString(2))).list();
  for(var row:usage){try{var payload=json.readTree(row.get(1));input+=payload.path("inputTokens").asLong(0);output+=payload.path("outputTokens").asLong(0);cached+=payload.path("cachedInputTokens").asLong(0);observed.add(row.get(0));}catch(RuntimeException ignored){}}
  var result=new LinkedHashMap<String,Object>();result.put("since",since);result.put("total",rows.size());result.put("counts",counts);
  result.put("completed",counts.getOrDefault("SUCCEEDED",0L));result.put("terminal",rows.stream().filter(r->Set.of("SUCCEEDED","FAILED","CANCELED","ROLLED_BACK").contains(r.status())).count());
  result.put("medianSeconds",durations.length==0?null:durations[(durations.length-1)/2]);result.put("p95Seconds",durations.length==0?null:durations[(int)Math.ceil(durations.length*.95)-1]);
  result.put("recentFailures",recent);result.put("longRunning",slow);result.put("sampleLimited",rows.stream().filter(r->r.kind().equals("assistant")).count()>2000||rows.stream().filter(r->r.kind().equals("fixed_work")).count()>2000);
  result.put("usage",Map.of("observedRuns",observed.size(),"inputTokens",input,"outputTokens",output,"cachedInputTokens",cached,"scope","仅统计供应商已返回的 Agent 用量，未覆盖的调用不计为零；不等同于账单金额"));return result;
 }
}
