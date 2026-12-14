package com.finflow.studio.data;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class SecretResolver {
    private final DataSecretStore encryptedSecrets;
    private final boolean hosted;

    public SecretResolver(DataSecretStore encryptedSecrets) {
        this(encryptedSecrets, "local");
    }

    @Autowired
    public SecretResolver(DataSecretStore encryptedSecrets, @Value("${finflow.release.mode:local}") String mode) {
        this.encryptedSecrets = encryptedSecrets;
        this.hosted = "hosted".equalsIgnoreCase(mode.trim());
    }

    // A connection owner chooses the destination. Server process secrets are never data credentials in hosted mode.
    void checkReference(String secretRef) {
        if (hosted && secretRef != null && secretRef.startsWith("env:")) {
            throw new IllegalArgumentException("托管环境不支持引用服务器环境变量，请在数据连接中重新填写专用凭据");
        }
    }

    public String resolve(String secretRef) {
        if (secretRef == null || secretRef.isBlank()) {
            return "";
        }
        if (secretRef.startsWith(DataSecretStore.PREFIX)) return encryptedSecrets.decrypt(secretRef);
        if (!secretRef.startsWith("env:")) throw new IllegalArgumentException("数据连接密码格式无效，请重新填写");
        checkReference(secretRef); // Also enforce the policy for connections saved before the upgrade.
        var variable = secretRef.substring(4);
        if (!variable.matches("[A-Z][A-Z0-9_]{1,127}")) {
            throw new IllegalArgumentException("环境变量名称格式不正确");
        }
        var value = System.getenv(variable);
        if (value == null) {
            throw new IllegalStateException("未找到连接密钥环境变量：" + variable);
        }
        return value;
    }
}
