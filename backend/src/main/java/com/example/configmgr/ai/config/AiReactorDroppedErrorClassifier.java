package com.example.configmgr.ai.config;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.Exceptions;
import reactor.core.publisher.Hooks;
import reactor.core.publisher.Operators;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Reactor dropped-error 的进程级归类：只把 JDK 取消链的
 * {@code CompletionException(CancellationException)} 降为独立计数 + DEBUG，其余保持 ERROR。
 */
@Component
public class AiReactorDroppedErrorClassifier {

    private static final Logger OPERATORS_LOGGER = LoggerFactory.getLogger(Operators.class);

    private static final Logger log = LoggerFactory.getLogger(AiReactorDroppedErrorClassifier.class);

    private static final AtomicLong CANCELLED_DROPPED = new AtomicLong();

    private static final AtomicBoolean INSTALLED = new AtomicBoolean();

    @PostConstruct
    void install() {
        if (INSTALLED.compareAndSet(false, true)) {
            Hooks.onErrorDropped(AiReactorDroppedErrorClassifier::classify);
        }
    }

    static void classify(Throwable dropped) {
        if (dropped instanceof CompletionException completion) {
            Throwable unwrapped = Exceptions.unwrap(completion.getCause());
            if (unwrapped instanceof CancellationException) {
                long count = CANCELLED_DROPPED.incrementAndGet();
                if (log.isDebugEnabled()) {
                    log.debug("dropped wrapped cancellation count={} type={}",
                            count, unwrapped.getClass().getName());
                }
                return;
            }
        }
        OPERATORS_LOGGER.error("Operator called default onErrorDropped", dropped);
    }

    static long cancelledDroppedCount() {
        return CANCELLED_DROPPED.get();
    }
}
