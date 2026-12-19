package com.example.configmgr.ai.tenant;

import org.springframework.core.task.TaskDecorator;

/**
 * 统一执行器装饰：在<b>提交线程</b>抓取完整运行上下文快照（身份 + 语言；语言缺失归一为 {@code ZH}），
 * 任务在池线程执行时通过 {@link RunContextScope} 显式回放，并在正常、异常或取消退出后恢复池线程
 * 进入前的原始完整上下文（不依赖 TTL 二次捕获）。
 *
 * <p>
 * 这里只提供基座与显式装饰能力；各执行器/定时器需逐项接入
 * （无装饰器的池不会自动传播身份 —— 恢复型任务仍必须按记录身份调用
 * {@link RequestContextUtils#useContext(long, long)}）。
 */
public class RequestContextTaskDecorator implements TaskDecorator {

    @Override
    public Runnable decorate(Runnable runnable) {
        RequestContext snapshot = RequestContextUtils.snapshot();
        return () -> {
            try (RunContextScope.Scope ignored = RunContextScope.open(snapshot.identity(), snapshot.language())) {
                runnable.run();
            }
        };
    }

}
