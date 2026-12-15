package com.example.configmgr.file;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.example.configmgr.common.LogThrottler;
import com.example.configmgr.config.AppProperties;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Constructor;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/**
 * 所有部署统一绝对路径闸门：不再区分 profile、数据源或 multiInstance 开关；
 * 相对路径在任何部署下都以同一规则启动失败。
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
        LogThrottler.flush();
    }

    @AfterEach
    void detachLogAppender() {
        this.guardLogger.detachAppender(this.logAppender);
    }

    @Test
    void defaultStoragePathIsAbsoluteUnderUserHomeAndAccepted() {
        String expected = Path.of(System.getProperty("user.home"), "config-mgr", "files")
            .toAbsolutePath()
            .toString();
        AppProperties properties = new AppProperties();

        assertThat(properties.getFile().getStoragePath()).isEqualTo(expected);
        assertThat(Path.of(properties.getFile().getStoragePath()).isAbsolute()).isTrue();
        assertThatCode(() -> new FileStorageMultiInstanceGuard(properties)).doesNotThrowAnyException();
    }

    @Test
    void relativePathFailsWithTheSameRuleInEveryDeployment() {
        AppProperties properties = properties("./data/files");

        assertThatThrownBy(() -> new FileStorageMultiInstanceGuard(properties))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("absolute")
            .hasMessageContaining(FileStorageMultiInstanceGuard.STORAGE_PATH_PROPERTY)
            .hasMessageContaining(FileStorageMultiInstanceGuard.STORAGE_PATH_ENV);
        assertThat(failureMessage(properties))
            .as("错误消息不得携带 profile/JDBC/multi-instance 旁路痕迹")
            .doesNotContain("profile=", "jdbc:", "multi-instance");
    }

    @Test
    void onlyAppPropertiesConstructorRemainsWithoutEnvironmentBypass() {
        Constructor<?>[] constructors = FileStorageMultiInstanceGuard.class.getConstructors();

        assertThat(constructors).hasSize(1);
        assertThat(constructors[0].getParameterTypes()).containsExactly(AppProperties.class);
    }

    @Test
    void absoluteStoragePathIsAcceptedInEveryDeployment() {
        AppProperties properties = properties(this.sharedRoot.toAbsolutePath().toString());

        assertThatCode(() -> new FileStorageMultiInstanceGuard(properties)).doesNotThrowAnyException();
    }

    @Test
    void blankOrUnresolvedPathAlsoFailsFastForEveryDeployment() {
        AppProperties blank = properties("  ");
        assertThatThrownBy(() -> new FileStorageMultiInstanceGuard(blank))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining(FileStorageMultiInstanceGuard.STORAGE_PATH_PROPERTY);

        AppProperties unresolved = properties("${APP_FILE_STORAGE_PATH}");
        assertThatThrownBy(() -> new FileStorageMultiInstanceGuard(unresolved))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("unresolved");
    }

    @Test
    void relativePathRejectionNeverEchoesTheConfiguredPath() {
        String configured = "./data/tenant-secret-files";
        AppProperties properties = properties(configured);

        assertThatThrownBy(() -> new FileStorageMultiInstanceGuard(properties))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining(FileStorageMultiInstanceGuard.STORAGE_PATH_PROPERTY)
            .hasMessageContaining("absolute")
            .hasMessageNotContaining(configured)
            .hasMessageNotContaining("profile=")
            .hasNoCause();
    }

    @Test
    void unresolvedPlaceholderRejectionNeverEchoesTheConfiguredValue() {
        AppProperties properties = properties("${APP_FILE_STORAGE_PATH}/tenant-secret-files");

        assertThatThrownBy(() -> new FileStorageMultiInstanceGuard(properties))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("unresolved")
            .hasMessageNotContaining("${")
            .hasMessageNotContaining("tenant-secret-files")
            .hasNoCause();
    }

    @Test
    void invalidPathFailureAndWarnKeepSanitizedThrowableWithoutConfiguredPath() {
        String marker = "tenant-secret-files";
        AppProperties properties = properties("/srv/" + marker + "\u0000broken");

        Throwable thrown = catchThrowable(() -> new FileStorageMultiInstanceGuard(properties));
        assertThat(thrown)
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("is not a valid path")
            .hasMessageNotContaining(marker);
        assertThat(thrown.getCause()).isInstanceOf(InvalidPathException.class);
        InvalidPathException sanitized = (InvalidPathException) thrown.getCause();
        assertThat(sanitized.getInput()).isEmpty();
        assertThat(sanitized.getReason()).isNotBlank();
        assertThat(sanitized.getMessage()).doesNotContain(marker).contains(sanitized.getReason());

        assertThat(this.logAppender.list).as("无效路径必须先留一条可观测的 WARN").isNotEmpty();
        ILoggingEvent event = this.logAppender.list.getLast();
        assertThat(event.getFormattedMessage())
            .contains(FileStorageMultiInstanceGuard.STORAGE_PATH_PROPERTY)
            .doesNotContain(marker);
        assertThat(event.getThrowableProxy()).as("WARN 必须保留脱敏 Throwable").isNotNull();
        assertThat(event.getThrowableProxy().getClassName()).isEqualTo(InvalidPathException.class.getName());
        assertThat(event.getThrowableProxy().getMessage())
            .doesNotContain(marker)
            .contains(sanitized.getReason());
    }

    private static AppProperties properties(String storagePath) {
        AppProperties properties = new AppProperties();
        properties.getFile().setStoragePath(storagePath);
        return properties;
    }

    private static String failureMessage(AppProperties properties) {
        try {
            new FileStorageMultiInstanceGuard(properties);
            return null;
        }
        catch (IllegalStateException ex) {
            return ex.getMessage();
        }
    }
}
