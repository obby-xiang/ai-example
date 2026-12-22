package com.example.configmgr.ai.run;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 规则冲突统一（2026-10-29 后端自动处理批）：把提示词里互相打架的三处收成一套口径。
 *
 * <p>本类只锁<b>提示词文本口径</b>（模型是否照做只能真机观察，本用例不声称验证模型调用）：
 * <ol>
 * <li>规则 10「页面级动作失败即停」保留规则 29 的<b>零副作用一次纠正</b>例外 —— 旧文本读成
 *     "任何失败都不得再动步骤"，与 29 的"回执给出纠正指引时允许一次不同的纠正动作"直接冲突；</li>
 * <li>挂起期间用户在向导里手动改了步骤：续跑按<b>任务权威步骤</b>同步继续，<b>不为此新增确认卡</b>
 *     （步骤同步是事实收敛，不是授权）；</li>
 * <li>任务已完成（COMPLETED）本身不构成下载/打开编辑器的授权 —— 只有用户明确意图才可调用。</li>
 * </ol>
 */
class SystemPromptRuleConflictUnificationTest {

	@Test
	void pageActionStopRetainsTheRule29ZeroSideEffectCorrectionException() {
		String prompt = ResilientChatService.SYSTEM_PROMPT;

		assertThat(prompt).as("页面级或只读调用失败后停止（不放宽）")
			.contains("页面级或只读调用失败后停止");
		assertThat(prompt).as("保留零副作用且回执明确纠正指引时的一次不同纠正例外")
			.contains("仅在零副作用且回执给出明确纠正指引时，允许一次不同纠正")
			.contains("不重复同参数或同目标调用")
			.contains("不绕过确认");
	}

	@Test
	void parkedManualStepChangeSyncsToAuthoritativeStepWithoutNewHitl() {
		String prompt = ResilientChatService.SYSTEM_PROMPT;

		assertThat(prompt).as("跨批后以最新披露、权威页面和任务步骤为准")
			.contains("跨批后以最新披露、权威页面和任务步骤为准");
		assertThat(prompt).as("当前事实只认当前权威上下文、真实确认记录和工具结果")
			.contains("只认当前权威上下文、真实确认记录和工具结果");
	}

	@Test
	void navigationFailureAlsoKeepsTheRule29CorrectionException() {
		String prompt = ResilientChatService.SYSTEM_PROMPT;

		assertThat(prompt).as("导航失败属于页面级失败，按页面级停止与一次纠正口径处理")
			.contains("页面级或只读调用失败后停止")
			.contains("允许一次不同纠正");
	}

	@Test
	void completedTaskAloneIsNotDownloadOrEditorAuthorization() {
		String prompt = ResilientChatService.SYSTEM_PROMPT;

		assertThat(prompt).as("任务 status 不能单独证明作业已完成或文件已保存")
			.contains("任务 status 不能单独证明特定类型作业已完成")
			.contains("不宣称作业已完成或文件已保存");
	}

	/**
	 * Task 1 第 4/5 项：条件与收尾口径只有一套。
	 */
	@Test
	void conditionAndWrapUpRulesNoLongerContradict() {
		String prompt = ResilientChatService.SYSTEM_PROMPT;

		assertThat(prompt).as("旧的'用户没提出就不要展开询问条件'必须删除")
			.doesNotContain("用户没提出就不要展开询问条件");
		assertThat(prompt).as("旧 start_export 确认卡细则不再写入主提示")
			.doesNotContain("start_export");
		assertThat(prompt).as("需要确认的动作必须走现有确认卡")
			.contains("需要用户确认的动作必须走现有确认卡")
			.contains("模型不得代替用户批准");
	}

}
