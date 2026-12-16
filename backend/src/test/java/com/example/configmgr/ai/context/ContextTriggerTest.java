package com.example.configmgr.ai.context;

import com.example.configmgr.ai.config.AiProperties;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 触发判定（L 组：C-09 / C-10，设计稿 §5.2）。
 *
 * <p>
 * 两个口径分开是本设计的核心：<b>展示用真值</b>（{@code usedNow}）、<b>触发用预估</b>（{@code nextEst}）。
 * 这组用例把 {@code nextEst} 的组成逐项钉死（漏加任一项都会在真实长会话里晚一轮才压缩，
 * 而晚一轮的代价是先撞上游 400），并把滞回的两个边界（59% 允许 / 62% 拒绝）钉死。
 */
class ContextTriggerTest {

	private static ContextTrigger trigger() {
		// 默认比例参数：reserve 13000 / 70-80-95 / 滞回 60；分母由调用方注入（L-89）
		return new ContextTrigger(new AiProperties.Context());
	}

	/** C-09：nextEst = used + completion + input + toolResults（四项精确相加）。 */
	@Test
	void c09NextEstIsTheExactSumOfFourTerms() {
		ContextTrigger.Decision decision = trigger().decide(128000, 1000, 200, 50, 300, true);

		assertThat(decision.nextEst()).isEqualTo(1550);
		assertThat(decision.limitTokens()).isEqualTo(128000);
		assertThat(decision.reserveTokens()).isEqualTo(13000);
		assertThat(decision.level()).isEqualTo(ContextTrigger.Level.NONE);
	}

	/** C-09 ②：分母是 {@code limit − reserve}（先扣 13K 预留再取比，不是对 limit 取比）。 */
	@Test
	void c09RatioUsesLimitMinusReserve() {
		// 80500 / 115000 = 0.7 恰好压线
		ContextTrigger.Decision decision = trigger().decide(128000, 80500, 0, 0, 0, true);

		assertThat(decision.ratio()).isCloseTo(0.7d, org.assertj.core.data.Offset.offset(1e-9));
		assertThat(decision.level()).as("恰好 70% 就算到线（>= 不是 >）").isEqualTo(ContextTrigger.Level.L1);
		// 若误用 limit 做分母：80500/128000 = 62.9% < 70% ⇒ 这里会红
	}

	/**
	 * L-89：分母只认调用方注入的值（resolver 取数），配置里的过渡键<b>不参与判定</b>。
	 *
	 * <p>漂移现场 = 过渡键 1500 / DB 128000。若本类仍读过渡键，1000 token 会被判成"已满"；
	 * 注入后 ratio 与展示面同一分母，结论是"远未到线"。
	 */
	@Test
	void denominatorIsInjectedAndTheTransitionalKeyIsNotConsulted() {
		AiProperties properties = new AiProperties();

		ContextTrigger.Decision decision = new ContextTrigger(properties.getContext()).decide(128000, 1000, 0, 0, 0,
				true);

		assertThat(decision.limitTokens()).isEqualTo(128000);
		assertThat(decision.ratio()).isCloseTo(1000d / 115000d, org.assertj.core.data.Offset.offset(1e-9));
		assertThat(decision.level()).isEqualTo(ContextTrigger.Level.NONE);
	}

	/** 谱系：80% / 95% 各自换级（批① 只执行 L1，但判级由本类如实给出）。 */
	@Test
	void ladderStepsAtEachThreshold() {
		ContextTrigger trigger = trigger();

		assertThat(trigger.decide(128000, 80499, 0, 0, 0, true).level()).isEqualTo(ContextTrigger.Level.NONE);
		assertThat(trigger.decide(128000, 92000, 0, 0, 0, true).level()).isEqualTo(ContextTrigger.Level.L2);
		assertThat(trigger.decide(128000, 109250, 0, 0, 0, true).level()).isEqualTo(ContextTrigger.Level.L3);
	}

	/** 每次最多升一级：从 L1 只能到 L2，不能一步跳到 L3。 */
	@Test
	void levelAdvancesAtMostOneStep() {
		assertThat(ContextTrigger.Level.NONE.advanceTo(ContextTrigger.Level.L3)).isEqualTo(ContextTrigger.Level.L1);
		assertThat(ContextTrigger.Level.L1.advanceTo(ContextTrigger.Level.L3)).isEqualTo(ContextTrigger.Level.L2);
		assertThat(ContextTrigger.Level.L2.advanceTo(ContextTrigger.Level.L3)).isEqualTo(ContextTrigger.Level.L3);
		assertThat(ContextTrigger.Level.L2.advanceTo(ContextTrigger.Level.NONE)).isEqualTo(ContextTrigger.Level.L2);
	}

	/**
	 * C-10：滞回 —— 压缩后真值 62% 不得再触发；59% 才允许。
	 *
	 * <p>C13 起分母与触发一致（{@code limit − effectiveReserve} = 115000）：62% / 59% 都按这个分母
	 * 取比（62% = 71300、59% = 67850），无固定前缀（{@code fixedPrefixTokens = 0}）。
	 */
	@Test
	void c10HysteresisBlocksReTriggerUntilBelowSixtyPercent() {
		ContextTrigger trigger = trigger();

		assertThat(trigger.isHysteresisUnlocked(71300, 0, 128000, true)).as("62% 未解锁").isFalse();
		assertThat(trigger.isHysteresisUnlocked(67850, 0, 128000, true)).as("59% 已解锁").isTrue();
		assertThat(trigger.isHysteresisUnlocked(71300, 0, 128000, false)).as("从未压缩过 ⇒ 直接解锁").isTrue();
		assertThat(trigger.isHysteresisUnlocked(120000, 0, 0, true)).as("上限未知 ⇒ 解锁").isTrue();
	}

	/**
	 * C13 / I3：<b>大固定前缀不得把 L2/L3 永久锁死</b>。
	 *
	 * <p>缺陷现场：压缩后基线已含 system+tools（C13 第 1 项），而滞回仍拿"整条基线 / limit"比 ——
	 * 一份 8000 token 的人设+工具集在 15000 窗口上就恒 ≥ 60%，于是 L2/L3（只有轮首能做）永远不触发，
	 * 会话只能靠轮内 L1/收窄苦撑。滞回要问的是"<b>可压缩的历史</b>还大不大"，不是"整条请求大不大"。
	 */
	@Test
	void c13BigFixedPrefixDoesNotLockHysteresisForever() {
		ContextTrigger trigger = trigger();

		// 15000 窗口 ⇒ 有效预留 7500 ⇒ 与触发一致的分母 7500；基线 9000 里 8000 是不可压缩前缀
		assertThat(trigger.isHysteresisUnlocked(9000, 8000, 15000, true))
			.as("可压缩历史 1000 / 7500 = 13% ⇒ 必须解锁（旧口径 9000/15000 = 60% ⇒ 永久锁死）").isTrue();
		// 反证：可压缩历史真的很大时仍然锁住（滞回本身不能失效）
		assertThat(trigger.isHysteresisUnlocked(14000, 8000, 15000, true))
			.as("可压缩历史 6000 / 7500 = 80% ⇒ 仍应锁住").isFalse();
	}

	/** 滞回锁住时，即便占比已越线也不给级别（但 ratio 照实返回，供观测）。 */
	@Test
	void lockedThresholdsNeverReturnALevel() {
		ContextTrigger.Decision decision = trigger().decide(128000, 100000, 0, 0, 0, false);

		assertThat(decision.level()).isEqualTo(ContextTrigger.Level.NONE);
		assertThat(decision.isTriggered()).isFalse();
		assertThat(decision.ratio()).isGreaterThan(0.8d);
	}

	/**
	 * C13：轮首 / 压缩后<b>没有真值</b>时，判据值取<b>整包估算</b>（system + tools + 历史 + 本轮输入）。
	 *
	 * <p>缺陷现场：旧口径只把"新输入"算进 nextEst，system 人设/工作区快照与工具 schema 一个字都不算 ——
	 * 小窗口模型（如 15000）上"system 3000 + tools 4000 + 历史 4000"的请求在轮首被判成未达线，
	 * 随后撞上游 400；压缩后的估算基线同样漏掉这两项，下一轮继续漏。
	 */
	@Test
	void c13WithoutTruthTheWholeRequestEstimateDrivesTheDecision() {
		// 无真值（used=0）：整包 12400（system 3000 + tools 4000 + 历史 4900 + 输入 500）
		ContextTrigger.Decision decision = trigger().decide(128000, 0, 0, 500, 0, 12400, true);

		assertThat(decision.nextEst()).as("漏算 system+tools 的旧口径只得到 500").isEqualTo(12400);
		assertThat(decision.level()).as("12400/115000 ≈ 10.8% ⇒ 未达线（如实）")
			.isEqualTo(ContextTrigger.Level.NONE);
	}

	/**
	 * C13：预留额度按<b>实际窗口</b>收口 —— 小窗口下 13000 的绝对预留会把分母压成 2000，
	 * 任何请求都被判成"三倍越线"（退化分母）。
	 *
	 * <p>收口规则 = 预留最多占窗口一半；15000 窗口下有效预留 7500，分母 7500。
	 */
	@Test
	void c13OversizedReserveIsClampedToTheRealWindow() {
		ContextTrigger.Decision decision = trigger().decide(15000, 6000, 0, 0, 0, true);

		assertThat(decision.reserveTokens()).as("预留不得吃掉整个窗口").isEqualTo(7500);
		assertThat(decision.ratio()).as("6000/7500 = 80%（未收口则会算成 6000/2000 = 300%）")
			.isCloseTo(0.8d, org.assertj.core.data.Offset.offset(1e-9));
		assertThat(decision.level()).as("80% ⇒ L2；退化分母会误判成 L3")
			.isEqualTo(ContextTrigger.Level.L2);
	}

	/**
	 * B1 / I1：滞回只锁<b>同级重复</b>，不阻止升级。
	 *
	 * <p>判据是原始目标级 vs 谱系位置：{@code rawLevel > lineage} ⇒ 允许触发；
	 * 同级重复仍由 {@code isHysteresisUnlocked} 抑制（调用方据此组合 armed）。
	 */
	@Test
	void hysteresisLocksSameLevelButAllowsUpgrade() {
		assertThat(ContextTrigger.isUpgradeAllowed(ContextTrigger.Level.L2, ContextTrigger.Level.L1))
			.as("raw=L2 > lineage=L1 ⇒ 允许升级").isTrue();
		assertThat(ContextTrigger.isUpgradeAllowed(ContextTrigger.Level.L3, ContextTrigger.Level.L2)).isTrue();
		assertThat(ContextTrigger.isUpgradeAllowed(ContextTrigger.Level.L1, ContextTrigger.Level.L1))
			.as("同级重复不允许借升级逃逸").isFalse();
		assertThat(ContextTrigger.isUpgradeAllowed(ContextTrigger.Level.NONE, ContextTrigger.Level.L1)).isFalse();
	}

	/**
	 * B1 / A2：硬越窗必须逃逸滞回（{@code nextEst >= limit}）。
	 *
	 * <p>缺陷现场：{@code armed=false} 把"压完仍 ≥60%"的会话永久锁死，下一次请求直接撞上游 400，
	 * 本地还在报 {@code hysteresis_locked}。
	 */
	@Test
	void hardOverflowBypassesHysteresis() {
		ContextTrigger trigger = trigger();

		assertThat(trigger.isHysteresisUnlocked(79360, 0, 128000, true)).as("62% ⇒ 滞回锁住").isFalse();
		assertThat(ContextTrigger.isHardOverflow(128000, 128000)).as("nextEst == limit ⇒ 硬越窗").isTrue();
		assertThat(ContextTrigger.isHardOverflow(130000, 128000)).isTrue();
		assertThat(ContextTrigger.isHardOverflow(127999, 128000)).isFalse();
		assertThat(ContextTrigger.isHardOverflow(100, 0)).as("上限未知不构成硬越窗").isFalse();
	}

	/** B1：预留必须取"配置预留 / 本轮真实 max_tokens"的较大值，再按窗口一半收口。 */
	@Test
	void reserveIncludesMaxOutput() {
		assertThat(ContextTrigger.effectiveReserve(128000, 13000, 0)).isEqualTo(13000);
		assertThat(ContextTrigger.effectiveReserve(128000, 13000, 32000))
			.as("真实 max_tokens 32000 > 配置预留 ⇒ 按 32000 留输出空间").isEqualTo(32000);
		assertThat(ContextTrigger.effectiveReserve(15000, 13000, 20000))
			.as("小窗口仍按一半收口，避免退化分母").isEqualTo(7500);
		// 轮首判定用同一公式：32000 输出预留把分母压到 96000
		ContextTrigger.Decision decision = trigger().decide(128000, 60000, 0, 0, 0, 0, true, 32000);
		assertThat(decision.reserveTokens()).isEqualTo(32000);
		assertThat(decision.ratio()).isCloseTo(60000d / 96000d, org.assertj.core.data.Offset.offset(1e-9));
	}

	/** 上限未知（降级态）：不发比例判定，ratio 恒 0。 */
	@Test
	void degradedWhenLimitUnknown() {
		ContextTrigger.Decision decision = trigger().decide(0, 100000, 0, 0, 0, true);

		assertThat(decision.isDegraded()).isTrue();
		assertThat(decision.ratio()).isZero();
		assertThat(decision.level()).isEqualTo(ContextTrigger.Level.NONE);
	}

	@Test
	void fromWireKeepsNullCaseAndJavaTrimSemantics() {
		assertThat(ContextTrigger.Level.fromWire(null)).isEqualTo(ContextTrigger.Level.NONE);
		assertThat(ContextTrigger.Level.fromWire("")).isEqualTo(ContextTrigger.Level.NONE);
		assertThat(ContextTrigger.Level.fromWire("   ")).isEqualTo(ContextTrigger.Level.NONE);
		assertThat(ContextTrigger.Level.fromWire(" L2 ")).isEqualTo(ContextTrigger.Level.L2);
		assertThat(ContextTrigger.Level.fromWire("\tL3\n")).isEqualTo(ContextTrigger.Level.L3);
		assertThat(ContextTrigger.Level.fromWire("l1")).isEqualTo(ContextTrigger.Level.L1);
		assertThat(ContextTrigger.Level.fromWire(" L4 ")).isEqualTo(ContextTrigger.Level.NONE);
		assertThat(ContextTrigger.Level.fromWire("L2\u00A0")).as("NBSP is not Java trim whitespace")
			.isEqualTo(ContextTrigger.Level.NONE);
		assertThat(ContextTrigger.Level.fromWire("L2\u2003")).as("em space is not Java trim whitespace")
			.isEqualTo(ContextTrigger.Level.NONE);
	}

}
