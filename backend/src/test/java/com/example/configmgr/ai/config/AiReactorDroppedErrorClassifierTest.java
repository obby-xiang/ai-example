package com.example.configmgr.ai.config;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Hooks;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Operators;
import reactor.util.context.Context;

import java.lang.reflect.Field;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.BiFunction;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 停止产生的 dropped cancellation 只做窄归类，真实失败仍 ERROR。
 *
 * <p>复现路径：受控 CompletionStage 在取消时以
 * {@code CompletionException(CancellationException)} 迟到完成，进入
 * {@link Operators#onErrorDropped} 的同一分发点。先证明默认 Hook 打 ERROR，再验证生产
 * 归类只吞下这一种外层包装；直接取消、其它包装和真实异常都必须保留 ERROR 与 Throwable。
 */
class AiReactorDroppedErrorClassifierTest {

    private static final Field ON_ERROR_DROPPED_HOOK = onErrorDroppedHookField();

    @Test
    void droppedWrapperCancellationIsClassifiedWithoutHidingRealErrors() {
        Logger operatorsLogger = (Logger) LoggerFactory.getLogger(Operators.class);
        Logger classifierLogger = (Logger) LoggerFactory.getLogger(AiReactorDroppedErrorClassifier.class);
        ListAppender<ILoggingEvent> operators = new ListAppender<>();
        ListAppender<ILoggingEvent> classifier = new ListAppender<>();
        Level originalClassifierLevel = classifierLogger.getLevel();
        operators.start();
        classifier.start();
        operatorsLogger.addAppender(operators);
        classifierLogger.addAppender(classifier);
        classifierLogger.setLevel(Level.DEBUG);
        Consumer<? super Throwable> previousHook = onErrorDroppedHook();
        setOnErrorDroppedHook(null);
        try {
            triggerLateCancellation();
            assertThat(operators.list).anySatisfy(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.ERROR);
                assertThat(event.getThrowableProxy().getClassName())
                        .isEqualTo(CompletionException.class.getName());
                assertThat(event.getThrowableProxy().getCause().getClassName())
                        .isEqualTo(CancellationException.class.getName());
            });

            operators.list.clear();
            classifier.list.clear();
            long classifiedBefore = AiReactorDroppedErrorClassifier.cancelledDroppedCount();
            Hooks.onErrorDropped(AiReactorDroppedErrorClassifier::classify);
            triggerLateCancellation();

            assertThat(operators.list).noneMatch(event -> event.getLevel() == Level.ERROR);
            assertThat(AiReactorDroppedErrorClassifier.cancelledDroppedCount())
                    .isEqualTo(classifiedBefore + 1);
            assertThat(classifier.list).anySatisfy(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.DEBUG);
                assertThat(event.getFormattedMessage()).contains("dropped wrapped cancellation");
            });

            operators.list.clear();
            Throwable directCancellation = new CancellationException("direct stop");
            Throwable wrappedReal = new CompletionException(new IllegalStateException("wrapped real"));
            Throwable directReal = new IllegalStateException("real failure");
            Throwable otherWrapper = new RuntimeException(
                    new CompletionException(new CancellationException("other wrapper")));
            Operators.onErrorDropped(directCancellation, Context.empty());
            Operators.onErrorDropped(wrappedReal, Context.empty());
            Operators.onErrorDropped(directReal, Context.empty());
            Operators.onErrorDropped(otherWrapper, Context.empty());

            assertThat(operators.list).hasSize(4).allSatisfy(event -> {
                assertThat(event.getLevel()).isEqualTo(Level.ERROR);
                assertThat(event.getThrowableProxy()).isNotNull();
            });
            assertThat(operators.list)
                    .extracting(event -> event.getThrowableProxy().getClassName())
                    .containsExactly(
                            CancellationException.class.getName(),
                            CompletionException.class.getName(),
                            IllegalStateException.class.getName(),
                            RuntimeException.class.getName());
        } finally {
            setOnErrorDroppedHook(previousHook);
            operatorsLogger.detachAppender(operators);
            classifierLogger.detachAppender(classifier);
            classifierLogger.setLevel(originalClassifierLevel);
        }
    }

    private static void triggerLateCancellation() {
        Mono.fromCompletionStage(new LateCancellationFuture()).subscribe().dispose();
    }

    private static Field onErrorDroppedHookField() {
        try {
            Field field = Hooks.class.getDeclaredField("onErrorDroppedHook");
            field.setAccessible(true);
            return field;
        }
        catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("Reactor Hooks.onErrorDroppedHook is unavailable", ex);
        }
    }

    @SuppressWarnings("unchecked")
    private static Consumer<? super Throwable> onErrorDroppedHook() {
        try {
            return (Consumer<? super Throwable>) ON_ERROR_DROPPED_HOOK.get(null);
        }
        catch (IllegalAccessException ex) {
            throw new IllegalStateException("Cannot read Reactor onErrorDropped hook", ex);
        }
    }

    private static void setOnErrorDroppedHook(Consumer<? super Throwable> hook) {
        try {
            ON_ERROR_DROPPED_HOOK.set(null, hook);
        }
        catch (IllegalAccessException ex) {
            throw new IllegalStateException("Cannot restore Reactor onErrorDropped hook", ex);
        }
    }

    /**
     * 受控迟到完成：取消时把 {@code CompletionException(CancellationException)} 交给
     * {@code MonoCompletionStage} 的 handle 回调，复现 JDK HttpClient 取消链的外层包装。
     */
    private static final class LateCancellationFuture extends CompletableFuture<String> {

        private BiFunction<? super String, Throwable, ?> handler;

        @Override
        public <U> CompletableFuture<U> handle(BiFunction<? super String, Throwable, ? extends U> fn) {
            this.handler = fn;
            return new CompletableFuture<>();
        }

        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            BiFunction<? super String, Throwable, ?> current = this.handler;
            if (current != null) {
                current.apply(null, new CompletionException(new CancellationException("late stop")));
            }
            return true;
        }
    }
}
