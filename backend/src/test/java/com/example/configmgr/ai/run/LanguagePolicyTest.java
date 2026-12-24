package com.example.configmgr.ai.run;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * A3-Y1（用户裁决 4B，2026-10-24）：回答语言口径<b>只声明一处</b> ——
 * 「AI 默认中文，用户使用其它语言则从其语言」。
 *
 * <p>修复前的形态是两条相反硬约束：主提示规则 1「始终使用中文回复」+ KB 规则 8「回答按用户所用语言生成」。
 * 两条都在"硬约束"层级、后者位置更近 ⇒ en 界面下同一份系统消息自相矛盾，行为随模型漂移。
 *
 * <p>本类锁四件事：
 * <ol>
 * <li>主提示不再有"始终中文"这类排它措辞；</li>
 * <li>主提示把回答语言交给本轮语言段，语言段声明用户语言优先与默认回退；</li>
 * <li>内部协议标识（API/工具名、错误码、工具参数等）明确保持原样、不翻译、不得本地化；</li>
 * <li>KB 规则 8 不再另立一套语言政策（不再出现"回答按用户所用语言生成"），只声明检索桥接与引用锚定。</li>
 * </ol>
 *
 * <p><b>证红方式</b>：把规则 1 改回「始终使用中文回复」⇒ 第 1 条红；删掉"跟随用户语言"或本轮语言段引用 ⇒
 * 第 2 条红；删掉内部标识保护句 ⇒ 第 3 条红；把 KB 规则 8 改回"回答按用户所用语言生成"⇒
 * {@code KbCitationIdConformanceTest#kbRulesDeferToTheSystemLanguageRequirement} 红。
 */
class LanguagePolicyTest {

	@Test
	void mainPromptNoLongerPinsChineseOnly() {
		assertThat(ResilientChatService.SYSTEM_PROMPT)
			.as("A3-Y1：排它措辞必须消失（它与 KB 规则 8 直接相反）")
			.doesNotContain("始终使用中文回复");
	}

	@Test
	void mainPromptDeclaresDefaultChineseAndFollowsUserLanguage() {
		assertThat(ResilientChatService.SYSTEM_PROMPT)
			.as("回答语言统一由本轮语言段裁决")
			.contains("回答语言遵循“回答语言（本轮）”");
		assertThat(new ReplyLanguage(ReplyLanguage.ZH).directive())
			.as("语言段声明用户语言优先与默认中文回退")
			.contains("当前实质请求的主导语言")
			.contains("用户显式语言要求 > 当前实质请求的主导语言")
			.contains("最终回退 ZH");
	}

	@Test
	void mainPromptDefersToThePerTurnLanguageRequirement() {
		assertThat(ResilientChatService.SYSTEM_PROMPT)
			.as("语言来源（Accept-Language → 本轮语言段）在提示词里必须有落点，否则前端 locale 传不进模型")
			.contains("回答语言（本轮）");
	}

	@Test
	void mainPromptProtectsInternalProtocolIdentifiers() {
		String prompt = ResilientChatService.SYSTEM_PROMPT;
		String directive = new ReplyLanguage(ReplyLanguage.ZH).directive();

		assertThat(prompt).contains("配置编码、任务号、作业号等原始标识必须与所依据工具结果逐字一致，不得改写");
		assertThat(directive).as("必须显式禁止翻译，否则'随用户语言'会把协议标识一起翻掉")
			.contains("API/工具名")
			.contains("错误码")
			.contains("工具参数")
			.contains("保持原样")
			.contains("不得本地化");
	}

	/**
	 * 多步工作流（2026-10-27 裁决更新）：规则 10 不再要求用户补一句下一步指令 —— 页面级动作在同一
	 * 运行内按批串行，新披露在下一批直接生效，模型自己接续。旧的"允许用户给出下一步指令"口径
	 * （以及更早的「请回复『继续』」）都必须消失。
	 *
	 * <p>语言中立：提示词骨架只有一份（单语），locale 只影响「回答语言（本轮）」段的目标语言 ——
	 * ZH 与 EN 下续作口径逐字同义，两份语言段都不得索取"下一步指令/请回复继续"。
	 */
	@Test
	void continueGuidanceInRuleTenIsLanguageNeutral() {
		String prompt = ResilientChatService.SYSTEM_PROMPT;

		assertThat(prompt)
			.as("不再要求用户给下一步指令：旧口径必须消失")
			.doesNotContain("允许用户给出下一步指令")
			.doesNotContain("请回复「继续」")
			.doesNotContain("引导用户回复继续指令");
		assertThat(prompt)
			.as("续作由模型在同一运行内按批接续，不靠用户补指令")
			.contains("跨批后以最新披露、权威页面和任务步骤为准")
			.contains("用户本轮完整意图沿当前披露和宿主流程连续推进");
		assertThat(new ReplyLanguage(ReplyLanguage.ZH).directive())
			.as("ZH 语言段不得索取继续指令")
			.doesNotContain("下一步指令")
			.doesNotContain("请回复")
			.doesNotContain("回复继续");
		assertThat(new ReplyLanguage(ReplyLanguage.EN).directive())
			.as("EN 只切换目标语言，续作口径与 ZH 同义：同样不得索取下一步指令")
			.doesNotContain("下一步指令")
			.doesNotContain("请回复")
			.doesNotContain("回复继续");
	}
}
