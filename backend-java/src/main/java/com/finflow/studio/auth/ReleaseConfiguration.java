package com.finflow.studio.auth;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
@Component
public class ReleaseConfiguration {
    public ReleaseConfiguration(@Value("${finflow.release.mode:local}") String mode,
        @Value("${finflow.auth.enabled:true}") boolean enabled,
        @Value("${finflow.auth.secure-cookie:false}") boolean secure,
        @Value("${finflow.auth.jwt-secret:}") String secret,
        @Value("${finflow.auth.default-password:}") String password) {
        if (!"hosted".equals(mode)) return;
        if (!enabled || !secure || secret.length()<48 || secret.toLowerCase().contains("change") || password.length()<12 || password.contains("CHANGE_ME"))
            throw new IllegalStateException("对外体验配置不完整：请启用登录和安全 Cookie，并配置独立的高强度会话密钥、初始管理密码及 HTTPS 网关");
    }
}
