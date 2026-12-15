package com.example.configmgr.file;

import com.example.configmgr.common.LogThrottler;
import com.example.configmgr.config.AppProperties;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.stereotype.Component;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Objects;

/**
 * 所有部署形态统一的启动期闸门：{@code app.file.storage-path} 必须是绝对路径。
 *
 * <h2>为什么必须绝对</h2>
 * 相对路径按<b>各实例的 JVM 工作目录</b>解析：同一份共享存储挂载在两个实例上时，A 的工作目录是
 * {@code /opt/app}、B 是 {@code /srv/app}，同一个存储键（{@code uuid.xlsx}）在两边会解析成两个不同目录
 * —— 「共享文件存储」名存实亡，表现为 A 上传、B 报文件不存在。因此不再区分部署形态或 profile，
 * 所有实例统一要求绝对路径，配错即<b>启动失败</b>。
 */
@Slf4j
@Component
public class FileStorageMultiInstanceGuard {

    /**
     * 属性名（与 {@code app.file.storage-path} 同键）。
     */
    public static final String STORAGE_PATH_PROPERTY = "app.file.storage-path";

    /**
     * 标准环境变量名（Spring relaxed binding：APP_FILE_STORAGE_PATH → app.file.storage-path）。
     */
    public static final String STORAGE_PATH_ENV = "APP_FILE_STORAGE_PATH";

    public FileStorageMultiInstanceGuard(AppProperties appProperties) {
        Objects.requireNonNull(appProperties, "appProperties");
        validateAbsolute(appProperties);
    }

    private static void validateAbsolute(AppProperties appProperties) {
        String value = appProperties.getFile().getStoragePath();
        if (StringUtils.isBlank(value)) {
            throw new IllegalStateException(STORAGE_PATH_PROPERTY
                    + " is not configured; every deployment requires an absolute path via environment variable "
                    + STORAGE_PATH_ENV);
        }
        if (Strings.CS.contains(value, "${")) {
            throw new IllegalStateException(STORAGE_PATH_PROPERTY
                    + " is unresolved; every deployment requires an explicit absolute path via environment variable "
                    + STORAGE_PATH_ENV);
        }
        Path path;
        try {
            path = Path.of(value);
        } catch (InvalidPathException ex) {
            InvalidPathException sanitized = new InvalidPathException("", ex.getReason());
            LogThrottler.warn(log, "FileStorageMultiInstanceGuard.invalidPath",
                    "File storage path is not a valid path (property={})", STORAGE_PATH_PROPERTY, sanitized);
            throw new IllegalStateException(STORAGE_PATH_PROPERTY + " is not a valid path", sanitized);
        }
        if (!path.isAbsolute()) {
            throw new IllegalStateException("Every deployment requires an absolute " + STORAGE_PATH_PROPERTY
                    + "; relative paths resolve against each instance's JVM working directory, so the same storage"
                    + " key can point to different directories. Configure an absolute path or environment variable "
                    + STORAGE_PATH_ENV);
        }
    }
}
