package com.example.configmgr.file;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.common.LogRateLimits;
import com.example.configmgr.config.AppProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.mock.env.MockEnvironment;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 多实例判据与路径闸门：<b>h2tcp 单独激活</b>也必须要求绝对路径；显式开关同样生效；
 * 默认单实例（无 profile、开关 false）继续允许相对路径。
 */
class FileStorageMultiInstanceGuardTest {

    @TempDir
    Path sharedRoot;

    private ListAppender<ILoggingEvent> logAppender;

    private Logger guardLogger;

    @BeforeEach
    void attachLogAppender() {
        this.guardLogger = (Logger) LoggerFactory.getLogger(FileStorageMultiInstanceGuard.class);
        this.logAppender = new ListAppender<>();
        this.logAppender.start();
        this.guardLogger.addAppender(this.logAppender);
        LogRateLimits.clear();
    }

    @AfterEach
    void detachLogAppender() {
        this.guardLogger.detachAppender(this.logAppender);
    }

    @Test
    void h2tcpDatasourceAloneRejectsRelativeStoragePath() {
        AppProperties properties = new AppProperties();
        properties.getFile().setStoragePath("./data/files");
        MockEnvironment environment = env();
        environment.withProperty("spring.datasource.url", "jdbc:h2:tcp://127.0.0.1:9092/./config_mgr");

        assertThatThrownBy(() -> new FileStorageMultiInstanceGuard(properties, environment))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("absolute")
            .hasMessageContaining(FileStorageMultiInstanceGuard.H2TCP_DATASOURCE_PREFIX);
    }

    @Test
    void h2SslDatasourceAlsoCountsAsSharedDatabase() {
        AppProperties properties = new AppProperties();
        properties.getFile().setStoragePath("./data/files");
        MockEnvironment environment = env();
        environment.withProperty("spring.datasource.url", "jdbc:h2:ssl://127.0.0.1:9092/./config_mgr");

        assertThatThrownBy(() -> new FileStorageMultiInstanceGuard(properties, environment))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining(FileStorageMultiInstanceGuard.H2SSL_DATASOURCE_PREFIX);
    }

    @Test
    void postgresqlDatasourceAloneRejectsRelativeStoragePath() {
        AppProperties properties = new AppProperties();
        properties.getFile().setStoragePath("./data/files");
        MockEnvironment environment = env();
        environment.withProperty("spring.datasource.url", "jdbc:postgresql://db:5432/config_mgr");

        assertThatThrownBy(() -> new FileStorageMultiInstanceGuard(properties, environment))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("absolute")
            .hasMessageContaining(FileStorageMultiInstanceGuard.POSTGRESQL_DATASOURCE_PREFIX);
    }

    @Test
    void fileAndMemoryDatasourcesKeepSingleInstanceDevWorking() {
        AppProperties properties = new AppProperties();
        properties.getFile().setStoragePath("./data/files");
        MockEnvironment file = env();
        file.withProperty("spring.datasource.url", "jdbc:h2:file:./data/config_mgr_db");
        MockEnvironment mem = env();
        mem.withProperty("spring.datasource.url", "jdbc:h2:mem:unit-test");

        assertThatCode(() -> new FileStorageMultiInstanceGuard(properties, file)).doesNotThrowAnyException();
        assertThatCode(() -> new FileStorageMultiInstanceGuard(properties, mem)).doesNotThrowAnyException();
    }

    @Test
    void defaultSingleInstanceDevKeepsRelativePathWorking() {
        AppProperties properties = new AppProperties();
        properties.getFile().setStoragePath("./data/files");

        assertThatCode(() -> new FileStorageMultiInstanceGuard(properties, env()))
            .as("默认单实例开发不受影响")
            .doesNotThrowAnyException();
    }

    @Test
    void h2tcpProfileAloneRejectsRelativeStoragePath() {
        AppProperties properties = new AppProperties();
        properties.getFile().setStoragePath("./data/files");

        assertThatThrownBy(() -> new FileStorageMultiInstanceGuard(properties, env("h2tcp")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("app.file.storage-path")
            .hasMessageContaining("absolute")
            .hasMessageContaining("profile=h2tcp")
            .hasMessageContaining(FileStorageMultiInstanceGuard.STORAGE_PATH_ENV);
    }

    @Test
    void postgresqlProfileAloneRejectsRelativeStoragePath() {
        AppProperties properties = new AppProperties();
        properties.getFile().setStoragePath("./data/files");

        assertThatThrownBy(() -> new FileStorageMultiInstanceGuard(properties, env("postgresql")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("profile=postgresql")
            .hasMessageContaining("absolute");
    }

    @Test
    void multiInstanceAndClusterProfilesAlsoEnforceAbsolutePath() {
        AppProperties properties = new AppProperties();
        properties.getFile().setStoragePath("./data/files");

        assertThatThrownBy(() -> new FileStorageMultiInstanceGuard(properties, env("multi-instance")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("profile=multi-instance");
        assertThatThrownBy(() -> new FileStorageMultiInstanceGuard(properties, env("cluster")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("profile=cluster");
    }

    @Test
    void explicitSwitchEnforcesWithoutAnyProfile() {
        AppProperties properties = new AppProperties();
        properties.getFile().setStoragePath("./data/files");
        properties.getFile().setMultiInstance(true);

        assertThatThrownBy(() -> new FileStorageMultiInstanceGuard(properties, env()))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("app.file.multi-instance=true")
            .hasMessageContaining("absolute");
    }

    @Test
    void blankOrUnresolvedPathAlsoFailsFastUnderH2tcp() {
        AppProperties blank = new AppProperties();
        blank.getFile().setStoragePath("  ");
        assertThatThrownBy(() -> new FileStorageMultiInstanceGuard(blank, env("h2tcp")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("app.file.storage-path");

        AppProperties unresolved = new AppProperties();
        unresolved.getFile().setStoragePath("${APP_FILE_STORAGE_PATH}");
        assertThatThrownBy(() -> new FileStorageMultiInstanceGuard(unresolved, env("h2tcp")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("unresolved");
    }

    @Test
    void absoluteStoragePathIsAcceptedUnderEveryMultiInstanceSignal() {
        AppProperties properties = new AppProperties();
        properties.getFile().setStoragePath(this.sharedRoot.toAbsolutePath().toString());

        assertThatCode(() -> new FileStorageMultiInstanceGuard(properties, env("h2tcp"))).doesNotThrowAnyException();
        assertThatCode(() -> new FileStorageMultiInstanceGuard(properties, env("postgresql")))
            .doesNotThrowAnyException();
        assertThatCode(() -> new FileStorageMultiInstanceGuard(properties, env("cluster", "multi-instance")))
            .doesNotThrowAnyException();
    }

    @Test
    void relativePathRejectionNeverEchoesTheConfiguredPath() {
        String configured = "./data/tenant-secret-files";
        AppProperties properties = new AppProperties();
        properties.getFile().setStoragePath(configured);

        assertThatThrownBy(() -> new FileStorageMultiInstanceGuard(properties, env("h2tcp")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("profile=h2tcp")
            .hasMessageContaining(FileStorageMultiInstanceGuard.STORAGE_PATH_PROPERTY)
            .hasMessageNotContaining(configured)
            .hasNoCause();
    }

    @Test
    void unresolvedPlaceholderRejectionNeverEchoesTheConfiguredValue() {
        AppProperties properties = new AppProperties();
        properties.getFile().setStoragePath("${APP_FILE_STORAGE_PATH}/tenant-secret-files");

        assertThatThrownBy(() -> new FileStorageMultiInstanceGuard(properties, env("h2tcp")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("unresolved")
            .hasMessageContaining("profile=h2tcp")
            .hasMessageNotContaining("${")
            .hasMessageNotContaining("tenant-secret-files")
            .hasNoCause();
    }

    @Test
    void invalidPathFailureAndWarnNeverEchoTheConfiguredPath() {
        String marker = "tenant-secret-files";
        AppProperties properties = new AppProperties();
        properties.getFile().setStoragePath("/srv/" + marker + "\u0000broken");

        assertThatThrownBy(() -> new FileStorageMultiInstanceGuard(properties, env("h2tcp")))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("is not a valid path")
            .hasMessageContaining("profile=h2tcp")
            .hasMessageNotContaining(marker)
            .hasNoCause();

        assertThat(this.logAppender.list).as("无效路径必须先留一条可观测的 WARN").isNotEmpty();
        for (ILoggingEvent event : this.logAppender.list) {
            assertThat(event.getFormattedMessage()).doesNotContain(marker);
            assertThat(event.getThrowableProxy())
                .as("原始 InvalidPathException 的消息含路径，不得作为 Throwable 记录")
                .isNull();
        }
    }

    private static MockEnvironment env(String... profiles) {
        MockEnvironment environment = new MockEnvironment();
        environment.setActiveProfiles(profiles);
        return environment;
    }
}
