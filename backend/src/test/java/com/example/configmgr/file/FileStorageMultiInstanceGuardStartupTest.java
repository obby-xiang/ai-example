package com.example.configmgr.file;

import com.example.configmgr.config.AppProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 启动面证据：所有部署形态都执行同一绝对路径校验；相对路径在任何 profile、JDBC URL 或
 * 遗留 multiInstance 属性下都启动失败，绝对路径正常启动并保留 Guard Bean。
 */
class FileStorageMultiInstanceGuardStartupTest {

    @TempDir
    Path sharedRoot;

    @Test
    void defaultConfigurationWithoutStorageOverrideStarts() {
        new ApplicationContextRunner()
            .withUserConfiguration(GuardConfig.class)
            .run(context -> {
                assertThat(context).hasNotFailed();
                assertThat(context).hasSingleBean(FileStorageMultiInstanceGuard.class);
            });
    }

    @Test
    void defaultProfileWithRelativeStoragePathFailsStartup() {
        new ApplicationContextRunner()
            .withUserConfiguration(GuardConfig.class)
            .withPropertyValues("app.file.storage-path=./data/files")
            .run(context -> {
                assertThat(context).hasFailed();
                assertThat(context.getStartupFailure())
                    .hasStackTraceContaining("absolute")
                    .hasStackTraceContaining(FileStorageMultiInstanceGuard.STORAGE_PATH_ENV);
            });
    }

    @Test
    void defaultProfileWithAbsoluteStoragePathStartsAndKeepsTheGuard() {
        new ApplicationContextRunner()
            .withUserConfiguration(GuardConfig.class)
            .withPropertyValues("app.file.storage-path=" + this.sharedRoot.toAbsolutePath())
            .run(context -> {
                assertThat(context).hasNotFailed();
                assertThat(context).hasSingleBean(FileStorageMultiInstanceGuard.class);
            });
    }

    @Test
    void profilesAndSharedDatasourcesUseTheSameAbsolutePathFailure() {
        for (String profile : new String[]{"h2tcp", "postgresql", "cluster", "multi-instance"}) {
            new ApplicationContextRunner()
                .withUserConfiguration(GuardConfig.class)
                .withPropertyValues("app.file.storage-path=./data/files")
                .withInitializer(context -> context.getEnvironment().setActiveProfiles(profile))
                .run(context -> {
                    assertThat(context).as(profile).hasFailed();
                    assertThat(context.getStartupFailure())
                        .as(profile)
                        .hasStackTraceContaining("absolute");
                    assertThat(failureText(context.getStartupFailure()))
                        .as(profile)
                        .doesNotContain("profile=");
                });
        }
        new ApplicationContextRunner()
            .withUserConfiguration(GuardConfig.class)
            .withPropertyValues(
                "spring.datasource.url=jdbc:h2:tcp://127.0.0.1:9092/./config_mgr",
                "app.file.storage-path=./data/files")
            .run(context -> {
                assertThat(context).hasFailed();
                assertThat(context.getStartupFailure())
                    .hasStackTraceContaining("absolute");
                assertThat(failureText(context.getStartupFailure()))
                    .doesNotContain("jdbc:h2:tcp:");
            });
    }

    @Test
    void legacyMultiInstancePropertyDoesNotBypassOrAlterValidation() {
        new ApplicationContextRunner()
            .withUserConfiguration(GuardConfig.class)
            .withPropertyValues(
                "app.file.storage-path=./data/files",
                "app.file.multi-instance=true")
            .run(context -> {
                assertThat(context).hasFailed();
                assertThat(context.getStartupFailure())
                    .hasStackTraceContaining("absolute");
                assertThat(failureText(context.getStartupFailure()))
                    .doesNotContain("app.file.multi-instance=true");
            });
    }

    @Test
    void localFileDatasourceAndSharedDatasourceBothAcceptAbsoluteStoragePath() {
        new ApplicationContextRunner()
            .withUserConfiguration(GuardConfig.class)
            .withPropertyValues(
                "spring.datasource.url=jdbc:h2:file:./data/config_mgr_db",
                "app.file.storage-path=" + this.sharedRoot.toAbsolutePath())
            .run(context -> assertThat(context).hasNotFailed());
        new ApplicationContextRunner()
            .withUserConfiguration(GuardConfig.class)
            .withPropertyValues(
                "spring.datasource.url=jdbc:h2:tcp://127.0.0.1:9092/./config_mgr",
                "app.file.storage-path=" + this.sharedRoot.toAbsolutePath())
            .run(context -> assertThat(context).hasNotFailed());
    }

    private static String failureText(Throwable failure) {
        StringBuilder text = new StringBuilder();
        for (Throwable current = failure; current != null; current = current.getCause()) {
            text.append(current.getMessage()).append('\n');
        }
        return text.toString();
    }

    @Configuration
    @EnableConfigurationProperties(AppProperties.class)
    static class GuardConfig {

        @Bean
        FileStorageMultiInstanceGuard fileStorageMultiInstanceGuard(AppProperties appProperties) {
            return new FileStorageMultiInstanceGuard(appProperties);
        }
    }
}
