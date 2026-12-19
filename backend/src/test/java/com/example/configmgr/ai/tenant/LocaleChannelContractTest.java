package com.example.configmgr.ai.tenant;

import com.example.configmgr.ai.gate.SpToolCallingManager;
import com.example.configmgr.ai.gate.ToolPreflightService;
import com.example.configmgr.ai.run.ReplyLanguage;
import com.example.configmgr.ai.run.ResilientChatService;
import com.example.configmgr.ai.run.ResumeService;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.common.ErrorBodyFactory;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 国际化第 3 步：单一语言通道的源码/反射契约。
 */
class LocaleChannelContractTest {

    @Test
    void errorBodyFactoryAcceptsExplicitStringLanguageAndHasNoRequestLocale() throws Exception {
        MethodView message = MethodView.of(ErrorBodyFactory.class.getMethod("message", String.class, String.class,
                String.class));
        assertThat(message.thirdParameter()).isEqualTo(String.class);
        assertThat(ErrorBodyFactory.class.getMethod("envelope", String.class, String.class, Map.class,
                String.class)).isNotNull();
        assertThat(ErrorBodyFactory.class.getMethod("problem", String.class, HttpStatus.class, String.class,
                Map.class, String.class, String.class)).isNotNull();
        assertThatThrownBy(() -> ErrorBodyFactory.class.getMethod("requestLocale"))
                .isInstanceOf(NoSuchMethodException.class);
        assertThat(Arrays.stream(ErrorBodyFactory.class.getMethods())
                .filter(method -> List.of("message", "envelope", "problem").contains(method.getName()))
                .flatMap(method -> Arrays.stream(method.getParameterTypes()))
                .noneMatch(Locale.class::equals))
                .isTrue();
    }

    @Test
    void replyLanguageExposesOnlyCanonicalZhEnAndStringEntry() throws Exception {
        assertThat(ReplyLanguage.class.getField("ZH").get(null)).isEqualTo("ZH");
        assertThat(ReplyLanguage.class.getField("EN").get(null)).isEqualTo("EN");
        assertThatThrownBy(() -> ReplyLanguage.class.getField("ZH_CN")).isInstanceOf(NoSuchFieldException.class);
        assertThatThrownBy(() -> ReplyLanguage.class.getField("EN_US")).isInstanceOf(NoSuchFieldException.class);
        assertThat(ReplyLanguage.class.getMethod("of", String.class)).isNotNull();
        assertThatThrownBy(() -> ReplyLanguage.class.getMethod("of", Locale.class))
                .isInstanceOf(NoSuchMethodException.class);
        assertThatThrownBy(() -> ReplyLanguage.class.getMethod("current")).isInstanceOf(NoSuchMethodException.class);
        assertThat(Arrays.stream(ReplyLanguage.class.getMethods())
                .filter(method -> method.getName().equals("of"))
                .flatMap(method -> Arrays.stream(method.getParameterTypes()))
                .noneMatch(Locale.class::equals))
                .isTrue();
    }

    @Test
    void replyLanguageNormalizesTagsAndDirectiveNeverCarriesRegionalTags() {
        assertThat(new ReplyLanguage("en-US").tag()).isEqualTo("EN");
        assertThat(new ReplyLanguage("zh-CN").tag()).isEqualTo("ZH");
        assertThat(new ReplyLanguage("de-DE").tag()).isEqualTo("ZH");
        assertThat(new ReplyLanguage("en-GB").isEnglish()).isTrue();
        assertThat(new ReplyLanguage("zh-CN").isEnglish()).isFalse();
        String zh = new ReplyLanguage("ZH").directive();
        String en = new ReplyLanguage("EN").directive();
        assertThat(zh).contains("当前 UI locale：ZH").contains("最终回退 ZH")
                .doesNotContain("zh-CN").doesNotContain("en-US");
        assertThat(en).contains("当前 UI locale：EN").contains("最终回退 ZH")
                .doesNotContain("zh-CN").doesNotContain("en-US");
    }

    @Test
    void resumeServiceHasNoLocaleOverloadAndResumeStateHasNoLanguageField() throws Exception {
        assertThat(Arrays.stream(ResumeService.class.getMethods())
                .filter(method -> method.getName().equals("resume"))
                .flatMap(method -> Arrays.stream(method.getParameterTypes()))
                .noneMatch(Locale.class::equals))
                .isTrue();
        assertThatThrownBy(() -> ResumeService.class.getMethod("resume", String.class, Locale.class))
                .isInstanceOf(NoSuchMethodException.class);
        Class<?> state = Arrays.stream(ResumeService.class.getDeclaredClasses())
                .filter(type -> type.getSimpleName().equals("ResumeState"))
                .findFirst().orElseThrow();
        assertThatThrownBy(() -> state.getDeclaredField("replyLocale")).isInstanceOf(NoSuchFieldException.class);
    }

    @Test
    void toolContextHasNoReplyLocaleKeyAndSpToolCallingManagerHasNoManualLocaleRecovery() throws Exception {
        assertThatThrownBy(() -> SpToolCallingManager.class.getField("TOOL_CONTEXT_REPLY_LOCALE"))
                .isInstanceOf(NoSuchFieldException.class);
        assertThatThrownBy(() -> SpToolCallingManager.class.getDeclaredMethod("replyLocaleOf", Prompt.class))
                .isInstanceOf(NoSuchMethodException.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> context = ReflectionTestUtils.invokeMethod(ResilientChatService.class, "toolContext",
                "run-1", "session-1", (RunSnapshot) null, 0L, (SpToolCallingManager.TurnTextCapture) null);
        assertThat(context).isNotNull().doesNotContainKey("replyLocale");
    }

    @Test
    void toolPreflightLanguageFollowsRequestContextAndDefaultsChinese() throws Exception {
        java.lang.reflect.Method isEnglish = ToolPreflightService.class.getDeclaredMethod("isEnglish");
        isEnglish.setAccessible(true);
        assertThat(isEnglish.invoke(null)).isEqualTo(false);
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(null, RequestContext.EN)) {
            assertThat(isEnglish.invoke(null)).isEqualTo(true);
        }
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(null, RequestContext.ZH)) {
            assertThat(isEnglish.invoke(null)).isEqualTo(false);
        }
    }

    @Test
    void productionLocaleChannelsAreLimitedToRequestLocaleAdapter() throws IOException {
        Path root = Paths.get("src/main/java");
        List<String> violations = new ArrayList<>();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                if (file.getFileName().toString().equals("RequestLocaleAdapter.java")) {
                    continue;
                }
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                for (int index = 0; index < lines.size(); index++) {
                    String line = lines.get(index);
                    String code = line.stripLeading();
                    if (code.startsWith("*") || code.startsWith("/*") || code.startsWith("//")) {
                        continue;
                    }
                    if (line.contains("LocaleContextHolder.") || line.contains("ReplyLanguage.current(")
                            || line.contains("ErrorBodyFactory.requestLocale(")
                            || line.contains("TOOL_CONTEXT_REPLY_LOCALE") || line.contains("replyLocale")) {
                        violations.add(file + ":" + (index + 1) + ": " + line.strip());
                    }
                }
            }
        }
        assertThat(violations).isEmpty();
    }

    private record MethodView(Class<?> thirdParameter) {

        private static MethodView of(java.lang.reflect.Method method) {
            return new MethodView(method.getParameterTypes()[2]);
        }
    }
}
