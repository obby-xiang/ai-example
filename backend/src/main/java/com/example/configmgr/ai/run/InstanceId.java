package com.example.configmgr.ai.run;

import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;

import java.net.InetAddress;
import java.util.UUID;

/**
 * 本进程的实例标识（{@code instance-<host>-pid<pid>-<随机后缀>}）——<b>进程内唯一值</b>。
 *
 * <p>为什么要有这个类：实例标识此前由 {@link RunStore} 在构造时现算，而租约设施
 * （{@link LeaseService}）也需要"我是谁"才能判可重入/占用拒。两处各算一次就会得到两个不同的串：
 * 认领值（{@code <epoch>|<instanceId>}）、租约 owner、台账 {@code executedBy} 三者的"自己"
 * 判据随即分裂（跨实例场景下表现为"自己写的记录读回来不认识"）。取值口径统一到本类，
 * 语义与 {@code RunStore.instanceId()} 同口径。
 */
@Slf4j
public final class InstanceId {

    private static final String VALUE = "instance-" + host() + "-pid" + ProcessHandle.current().pid() + "-"
            + StringUtils.left(UUID.randomUUID().toString(), 6);

    private InstanceId() {
    }

    /**
     * 本进程的实例标识（同进程内恒定）。
     */
    public static String get() {
        return VALUE;
    }

    private static String host() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception ex) {
            log.warn("host name lookup failed; instance id falls back to 'unknown'", ex);
            return "unknown";
        }
    }

}
