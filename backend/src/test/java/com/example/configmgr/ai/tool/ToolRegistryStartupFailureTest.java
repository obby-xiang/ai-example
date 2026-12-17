package com.example.configmgr.ai.tool;

import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 工具启动期不变量仍须 fail-fast：空 scope 与非法风险/通道组合必须在 {@code init} 拒绝启动。
 *
 * <p>工具对象改由构造器显式传入，测试直接用显式工具实例验证，不再依赖容器全 Bean 扫描。
 */
class ToolRegistryStartupFailureTest {

    @Test
    void emptyToolScopeFailsStartupInsteadOfDividingDisclosureAndExecution() {
        ToolRegistry registry = new ToolRegistry(new EmptyScopeTool());

        assertThatThrownBy(registry::init)
                .as("空 scope 在披露面=不披露、执行面=放行，是静默扩大授权面 ⇒ 必须启动失败")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("工具 scope 为空")
                .hasMessageContaining("empty_scope_tool");
    }

    @Test
    void riskChannelInvariantFailsStartup() {
        ToolRegistry dangerousFrontend = new ToolRegistry(new DangerousFrontendTool());
        assertThatThrownBy(dangerousFrontend::init)
                .as("DANGER+FRONTEND 会让后端等确认、前端等回灌 ⇒ 死卡，必须启动失败")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("风险/通道不变量")
                .hasMessageContaining("dangerous_frontend_tool");

        ToolRegistry backendWrite = new ToolRegistry(new BackendWriteTool());
        assertThatThrownBy(backendWrite::init)
                .as("WRITE+BACKEND 会被 kindOf 判成直执行 ⇒ 可逆写绕过确认门，必须启动失败")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("风险/通道不变量")
                .hasMessageContaining("backend_write_tool");
    }

    static class EmptyScopeTool {

        @Tool(name = "empty_scope_tool", description = "受控替身：显式空 scope")
        @ToolScope({})
        public String empty(@ToolParam(description = "占位参数") String value) {
            return value;
        }
    }

    static class DangerousFrontendTool {

        @Tool(name = "dangerous_frontend_tool", description = "受控替身：DANGER+FRONTEND 的非法组合")
        @ToolScope({ "*" })
        @ToolRisk(ToolMeta.RiskLevel.DANGER)
        @ToolChannel(ToolMeta.Channel.FRONTEND)
        public String run(@ToolParam(description = "占位参数") String value) {
            return value;
        }
    }

    static class BackendWriteTool {

        @Tool(name = "backend_write_tool", description = "受控替身：WRITE+BACKEND 的非法组合")
        @ToolScope({ "*" })
        @ToolRisk(ToolMeta.RiskLevel.WRITE)
        @ToolChannel(ToolMeta.Channel.BACKEND)
        public String run(@ToolParam(description = "占位参数") String value) {
            return value;
        }
    }

}
