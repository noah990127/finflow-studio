package com.finflow.studio.auth;
import org.springframework.stereotype.Component;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
@Component
public class LoginThrottle {
    private record Window(long start,int attempts) { }
    private final Map<String,Window> windows=new HashMap<>();
    public synchronized void check(String address,String username) {
        long now=Instant.now().getEpochSecond();
        windows.entrySet().removeIf(e->now-e.getValue().start()>=600);
        take("global",now,120,60);
        take("ip:"+address,now,120,600);
        take("user:"+username,now,10,600);
    }
    private void take(String key,long now,int maximum,int seconds) {
        var window=windows.get(key);
        if(window==null || now-window.start()>=seconds) window=new Window(now,0);
        if(window.attempts()>=maximum || windows.size()>=10000 && !windows.containsKey(key)) throw new RateLimitException("登录尝试较多，请稍后再试");
        windows.put(key,new Window(window.start(),window.attempts()+1));
    }
    public synchronized void success(String username){windows.remove("user:"+username);}
}
