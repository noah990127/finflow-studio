package com.finflow.studio.assistant;
import com.finflow.studio.auth.RateLimitException;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.util.concurrent.*;
import java.util.stream.IntStream;
import static org.assertj.core.api.Assertions.*;
class ExecutionCapacityTest {
 @Test void concurrentAdmissionNeverExceedsDailyBudget() throws Exception {
  var jdbc=JdbcClient.create(new DriverManagerDataSource("jdbc:h2:mem:capacity;DB_CLOSE_DELAY=-1","sa",""));
  jdbc.sql("create table user_account(username varchar(64),enabled boolean,usage_day varchar(10),usage_count integer)").update();
  jdbc.sql("insert into user_account values('user',true,'',0)").update();
  var capacity=new ExecutionCapacity(jdbc,true,2,1,3);
  try(var executor=Executors.newVirtualThreadPerTaskExecutor()){
   var tasks=IntStream.range(0,20).mapToObj(i->(Callable<Boolean>)()->{try{capacity.admit("user");return true;}catch(RateLimitException e){return false;}}).toList();
   int accepted=0;for(var result:executor.invokeAll(tasks))if(result.get())accepted++;
   assertThat(accepted).isEqualTo(3);
  }
  assertThat(capacity.acquire("fixed","a")).isTrue();assertThat(capacity.acquire("fixed","a")).isFalse();
  assertThat(capacity.acquire("fixed","b")).isTrue();assertThat(capacity.acquire("fixed","c")).isFalse();
  capacity.release("fixed","a");assertThat(capacity.acquire("fixed","c")).isTrue();
 }
}
