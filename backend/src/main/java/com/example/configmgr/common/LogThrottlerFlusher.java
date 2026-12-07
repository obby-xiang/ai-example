package com.example.configmgr.common;

import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;

/**
 * 进程关闭时刷新日志节流窗口，让被抑制的计数在退出前落日志。
 */
@Component
public class LogThrottlerFlusher {

    @PreDestroy
    public void close() {
        LogThrottler.flush();
    }
}
