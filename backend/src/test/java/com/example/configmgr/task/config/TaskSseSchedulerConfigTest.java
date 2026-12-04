package com.example.configmgr.task.config;

import com.alibaba.ttl.threadpool.TtlExecutors;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.scheduling.concurrent.CustomizableThreadFactory;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 任务通道事件调度器：Spring {@link CustomizableThreadFactory} + 原有有界形状与取消策略 +
 * 组合式生命周期 owner 的有限关闭。
 */
class TaskSseSchedulerConfigTest {

	@Test
	void schedulerUsesSpringCustomizableThreadFactoryAndKeepsBoundedShape() throws Exception {
		TaskSseSchedulerConfig config = new TaskSseSchedulerConfig();
		TaskSseSchedulerConfig.TaskEventSchedulerLifecycle lifecycle = config.taskEventSchedulerLifecycle();
		try {
			ScheduledExecutorService scheduler = config.taskEventScheduler(lifecycle);
			ScheduledThreadPoolExecutor raw = (ScheduledThreadPoolExecutor) TtlExecutors.unwrap(scheduler);

			assertThat(raw.getThreadFactory()).isInstanceOf(CustomizableThreadFactory.class);
			assertThat(raw.getCorePoolSize()).isEqualTo(2);
			assertThat(raw.getRemoveOnCancelPolicy()).isTrue();
			assertThat(raw.getExecuteExistingDelayedTasksAfterShutdownPolicy()).isFalse();

			assertThat(TaskSseSchedulerConfig.class
					.getDeclaredMethod("taskEventSchedulerLifecycle")
					.getAnnotation(Bean.class).destroyMethod()).isEqualTo("close");
			assertThat(TaskSseSchedulerConfig.class
					.getDeclaredMethod("taskEventScheduler",
							TaskSseSchedulerConfig.TaskEventSchedulerLifecycle.class)
					.getAnnotation(Bean.class).destroyMethod())
					.as("调度器 Bean 不得自行推断/执行关闭，避免与生命周期 owner 重复关闭")
					.isEmpty();
		}
		finally {
			lifecycle.close();
		}
	}

	@Test
	void lifecycleCloseIsBoundedAndIdempotent() {
		TaskSseSchedulerConfig.TaskEventSchedulerLifecycle lifecycle =
				new TaskSseSchedulerConfig().taskEventSchedulerLifecycle();
		ScheduledThreadPoolExecutor raw =
				(ScheduledThreadPoolExecutor) TtlExecutors.unwrap(lifecycle.scheduler());

		lifecycle.close();
		assertThat(raw.isShutdown()).isTrue();
		assertThat(raw.isTerminated()).isTrue();

		lifecycle.close();
		assertThat(raw.isTerminated()).isTrue();
	}
}
