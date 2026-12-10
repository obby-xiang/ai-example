package com.example.configmgr.ai.run;

import com.example.configmgr.ai.tool.AiToolNames;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 主提示词（现行 13 条）与能力包的规则口径锁。
 *
 * <p>本类只锁<b>提示词文本口径</b>（模型是否照做只能真机观察，本用例不声称验证模型调用）：
 * <ol>
 * <li>第 10 条「页面级或只读调用失败即停」保留<b>零副作用一次纠正</b>窄例外，
 *     并继续禁止同参数/同目标重试与绕过确认卡；</li>
 * <li>挂起/跨批后按<b>最新披露与权威步骤</b>继续，步骤同步不新增确认卡；</li>
 * <li>任务 COMPLETED 本身不构成下载授权，下载仍须用户明确意图（编辑器能力已退役）。</li>
 * </ol>
 */
class SystemPromptRuleConflictUnificationTest {

	@Test
	void pageActionStopRetainsTheZeroSideEffectCorrectionException() {
		String prompt = ResilientChatService.SYSTEM_PROMPT;

		assertThat(prompt).as("第 10 条的失败即停仍然存在（不放宽）")
			.contains("页面级或只读调用失败即停");
		assertThat(prompt).as("第 10 条明确保留零副作用一次纠正例外")
			.contains("仅当本次零副作用且回执给出明确纠正指引时，允许一次不同纠正动作");
		assertThat(prompt).as("例外只放宽\u201C一次不同的纠正动作\u201D，同参数/同目标重试仍在禁止之列")
			.contains("允许一次不同纠正动作")
			.contains("不得重试同参数/同目标")
			.contains("也不得借此绕过确认卡");
	}

	@Test
	void parkedManualStepChangeSyncsToAuthoritativeStepWithoutNewHitl() {
		String prompt = ResilientChatService.SYSTEM_PROMPT;
		String navigationRules = PromptRulePacks.render(Set.of(AiToolNames.NAVIGATE_TO));

		assertThat(prompt).as("跨批/挂起后按最新披露与权威页面/步骤为准，不沿用历史旧步骤")
			.contains("跨批后以最新披露和权威页面/步骤为准");
		assertThat(navigationRules).as("导航规则同样按权威步骤继续，不要求用户重复原始意图")
			.contains("完整执行时按最新披露和权威步骤继续")
			.contains("不要求用户重复原始意图");
		assertThat(prompt).as("步骤同步不新增 HITL：只有确认卡待决时才提示批准，不重复确认")
			.contains("只有确认卡待决时才提示用户批准")
			.contains("不得对已有有效裁决的同一动作重复确认");
	}

	@Test
	void navigationFailureAlsoKeepsTheCorrectionException() {
		String prompt = ResilientChatService.SYSTEM_PROMPT;
		String navigationRules = PromptRulePacks.render(Set.of(AiToolNames.NAVIGATE_TO));

		assertThat(navigationRules).as("导航规则存在，且只负责打开目标页面或向导")
			.contains("navigate_to 只负责打开目标页面或向导");
		assertThat(prompt).as("导航属页面级动作 ⇒ 失败即停与零副作用一次纠正例外同样适用")
			.contains("页面级或只读调用失败即停")
			.contains("仅当本次零副作用且回执给出明确纠正指引时，允许一次不同纠正动作")
			.contains("不得重试同参数/同目标");
	}

	@Test
	void completedTaskAloneIsNotDownloadAuthorization() {
		String prompt = ResilientChatService.SYSTEM_PROMPT;
		String downloadRules = PromptRulePacks.render(Set.of(AiToolNames.DOWNLOAD_EXPORT_FILES));

		assertThat(prompt).as("任务 COMPLETED 不替代作业状态，不构成下载授权")
			.contains("任务 COMPLETED 本身不能替代 EXPORT 作业状态");
		assertThat(downloadRules).as("完成状态本身不是授权，不得自动下载")
			.contains("任务或作业完成状态本身不是授权，不得自动下载");
		assertThat(downloadRules).as("下载仍需用户明确意图（原有口径保留）")
			.contains("只有用户明确提出下载既有导出文件意图时才调用 download_export_files")
			.contains("查看导出文件不等于下载");
	}

	/**
	 * 条件与收尾口径只有一套。
	 * <ul>
	 * <li>「用户没提出就不要展开询问条件」与能力包冲突，删除；</li>
	 * <li>按权威步骤推进（不得在选择步骤直接跳步）；</li>
	 * <li>需要确认的动作走各自确认卡，禁止绕过 DANGER、不得代替用户确认。
	 *     {@code start_export} 已退役，不得为旧断言恢复工具字面量。</li>
	 * </ul>
	 */
	@Test
	void conditionAndWrapUpRulesNoLongerContradict() {
		String prompt = ResilientChatService.SYSTEM_PROMPT;

		assertThat(prompt).as("旧的'用户没提出就不要展开询问条件'与能力包冲突，必须删除")
			.doesNotContain("用户没提出就不要展开询问条件");
		assertThat(prompt).as("按权威步骤推进：不得从选择步骤直接跳步")
			.contains("跨批后以最新披露和权威页面/步骤为准");
		assertThat(prompt).as("确认动作走各自确认卡，禁止绕过 DANGER（start_export 已退役，不恢复该工具）")
			.contains("需要确认的动作必须走各自确认卡")
			.contains("禁止绕过 DANGER")
			.doesNotContain("start_export");
		assertThat(prompt).as("确认卡只承接发起，批准后才真实执行")
			.contains("宿主筛选确认卡批准前不得真实执行")
			.contains("批准后再真实执行");
	}

}
