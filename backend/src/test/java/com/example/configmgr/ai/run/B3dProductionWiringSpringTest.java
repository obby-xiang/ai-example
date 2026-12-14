package com.example.configmgr.ai.run;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B3d 生产装配：真实 Spring 上下文必须注册会话 claim Bean，并用七参装配 RecoveryCoordinator。
 *
 * <p>缺协作者的失败关闭行为由 {@link RecoveryCoordinatorCollaboratorContractTest} 断言；
 * 本类只验证生产上下文确实把这些必需协作者接进来。
 */
@SpringBootTest
@TestPropertySource(properties = {
		"spring.datasource.url=jdbc:h2:mem:b3d-wiring;DB_CLOSE_DELAY=-1",
		"spring.ai.openai.api-key=",
		"app.ai.config.reload-interval=0s" })
class B3dProductionWiringSpringTest {

	@Autowired
	private ApplicationContext context;

	@Test
	void productionContextWiresClaimCoordinatorAndSevenArgRecoveryCollaborators() {
		assertThat(this.context.getBeanNamesForType(ClaimCoordinator.class))
			.as("生产上下文必须注册 ClaimCoordinator Bean").isNotEmpty();
		ClaimCoordinator claims = this.context.getBean(ClaimCoordinator.class);
		RecoveryCoordinator coordinator = this.context.getBean(RecoveryCoordinator.class);

		assertThat(ReflectionTestUtils.getField(coordinator, "facts"))
			.as("RecoveryCoordinator 必须注入 B1 事实存储").isNotNull();
		assertThat(ReflectionTestUtils.getField(coordinator, "runs"))
			.as("RecoveryCoordinator 必须注入 RunStore").isNotNull();
		assertThat(ReflectionTestUtils.getField(coordinator, "mapper"))
			.as("RecoveryCoordinator 必须注入 RecoveryViewMapper").isNotNull();
		assertThat(ReflectionTestUtils.getField(coordinator, "resultViewResolver"))
			.as("RecoveryCoordinator 必须注入 ResultViewResolver").isNotNull();
		assertThat(ReflectionTestUtils.getField(coordinator, "claims"))
			.as("RecoveryCoordinator 必须使用上下文中的 ClaimCoordinator").isSameAs(claims);
		assertThat(ReflectionTestUtils.getField(coordinator, "tools"))
			.as("RecoveryCoordinator 必须注入工具协作者").isNotNull();
		assertThat(ReflectionTestUtils.getField(coordinator, "chat"))
			.as("RecoveryCoordinator 必须注入聊天协作者").isNotNull();

		com.example.configmgr.ai.gate.ConfirmGate gate =
			this.context.getBean(com.example.configmgr.ai.gate.ConfirmGate.class);
		assertThat(ReflectionTestUtils.getField(gate, "claimCoordinator"))
			.as("ConfirmGate 的前端结果/dismiss 决策写必须使用上下文中的 ClaimCoordinator")
			.isSameAs(claims);
	}

}
