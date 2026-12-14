package com.finflow.studio.data;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DataSecretStoreTest {
    @TempDir Path tempDir;

    @Test
    void encryptsPasswordsAtRestAndDecryptsOnlyThroughResolver() {
        var store = new DataSecretStore(tempDir.resolve("connection.key").toString());
        var encrypted = store.encrypt("budget-db-password");

        assertThat(encrypted).startsWith("enc:v1:").doesNotContain("budget-db-password");
        assertThat(store.decrypt(encrypted)).isEqualTo("budget-db-password");
        assertThat(new SecretResolver(store).resolve(encrypted)).isEqualTo("budget-db-password");
    }

    @Test
    void hostedModeRejectsBothNewAndPersistedServerReferencesWithoutRevealingTheirNames() {
        var store = new DataSecretStore(tempDir.resolve("connection.key").toString());
        var hosted = new SecretResolver(store, "hosted");
        for (String ref : java.util.List.of("env:PATH", "env:UNCONFIGURED_TEST_NAME")) {
            assertThatThrownBy(() -> hosted.checkReference(ref))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("专用凭据");
            assertThatThrownBy(() -> hosted.resolve(ref))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("专用凭据")
                    .hasMessageNotContaining(ref.substring(4));
        }
        assertThat(hosted.resolve(store.encrypt("budget-password"))).isEqualTo("budget-password");
        assertThat(hosted.resolve("")).isEmpty();
        assertThat(hosted.resolve(null)).isEmpty();
    }

    @Test
    void localDataSourceEnvironmentReferencesStillWork() {
        var local = new SecretResolver(new DataSecretStore(tempDir.resolve("connection.key").toString()), "local");
        assertThat(local.resolve("env:PATH")).isEqualTo(System.getenv("PATH"));
    }

    @Test
    void rejectsTamperedCiphertext() {
        var store = new DataSecretStore(tempDir.resolve("connection.key").toString());
        var encrypted = store.encrypt("secret");

        assertThatThrownBy(() -> store.decrypt(encrypted + "broken"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("重新填写");
    }
}
