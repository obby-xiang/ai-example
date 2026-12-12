package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tool.FrontendToolGuard;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.ai.resultview.ToolResultViewProvider;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * P01-G1 C06：{@link SpToolCallingManager} 两处可选注入列表改为
 * {@code List.copyOf(CollectionUtils.emptyIfNull(x))} 后的 null 与源隔离口径。
 */
class SpToolCallingManagerInjectionNullnessTest {

    @Test
    void optionalInjectionListsAcceptNullAndCopyTheirSources() {
        FrontendToolGuard guard = new FrontendToolGuard() {
            @Override
            public boolean isSupported(String toolName) {
                return true;
            }

            @Override
            public Verdict inspectResult(String argumentsJson, String resultJson) {
                return Verdict.accept();
            }
        };
        List<FrontendToolGuard> guardSource = new ArrayList<>(List.of(guard));
        SpToolCallingManager manager = SpToolCallingManagerTestFactory.create(mock(RunStore.class),
                mock(RunRegistry.class), mock(ConfirmGate.class), mock(ToolRegistry.class),
                mock(MessageJsonCodec.class), mock(ToolActivityBeacon.class), mock(CancellationRegistry.class),
                mock(ToolResultLimiter.class), guardSource);
        guardSource.clear();
        @SuppressWarnings("unchecked")
        List<FrontendToolGuard> guards = (List<FrontendToolGuard>) ReflectionTestUtils.getField(manager,
                "frontendGuards");
        assertThat(guards).as("构造 null 之外的源列表被复制").hasSize(1);
        assertThatThrownBy(() -> guards.add(guard)).isInstanceOf(UnsupportedOperationException.class);

        SpToolCallingManager nullGuards = SpToolCallingManagerTestFactory.create(mock(RunStore.class),
                mock(RunRegistry.class), mock(ConfirmGate.class), mock(ToolRegistry.class),
                mock(MessageJsonCodec.class), mock(ToolActivityBeacon.class), mock(CancellationRegistry.class),
                mock(ToolResultLimiter.class), null);
        assertThat((Collection<?>) ReflectionTestUtils.getField(nullGuards, "frontendGuards"))
                .as("null 守卫表 → 空表").isEmpty();

        ToolResultViewProvider provider = new ToolResultViewProvider() {
            @Override
            public boolean isSupported(String toolName) {
                return true;
            }

            @Override
            public com.example.configmgr.ai.resultview.ResultView build(String toolCallId, String toolName,
                                                                       String resultText) {
                return null;
            }        };
        nullGuards.setResultViewProviders(null);
        assertThat((Collection<?>) ReflectionTestUtils.getField(nullGuards, "resultViewProviders"))
                .as("setter null → 空表").isEmpty();
        List<ToolResultViewProvider> providerSource = new ArrayList<>(List.of(provider));
        nullGuards.setResultViewProviders(providerSource);
        providerSource.clear();
        @SuppressWarnings("unchecked")
        List<ToolResultViewProvider> providers = (List<ToolResultViewProvider>) ReflectionTestUtils
                .getField(nullGuards, "resultViewProviders");
        assertThat(providers).as("源列表后改不影响注入结果").hasSize(1);
        assertThatThrownBy(() -> providers.add(provider)).isInstanceOf(UnsupportedOperationException.class);
    }

}
