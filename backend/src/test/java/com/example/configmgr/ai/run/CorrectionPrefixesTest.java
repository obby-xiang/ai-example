package com.example.configmgr.ai.run;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P01-G1 C12：{@code text == null || !text.startsWith(prefix)} 改为
 * {@code StringUtils.startsWith} 后的前缀判定口径。
 *
 * <p>null/空 prefix 仍由方法入口早退拦截；非空 prefix 下 text null、已带前缀、未带前缀三条路径不变。
 */
class CorrectionPrefixesTest {

    private static final String PREFIX = "【更正】";

    @Test
    void prefixMatchingKeepsNullAndEmptyPrefixEarlyReturnAndStartsWithSemantics() {
        List<Message> history = new ArrayList<>();
        history.add(new UserMessage("原始问题"));
        history.add(new AssistantMessage("普通回答"));

        assertThat(CorrectionPrefixes.historyWithSingleCorrectionPrefix(null, PREFIX))
                .as("null history → 空表").isEmpty();
        List<Message> copied = CorrectionPrefixes.historyWithSingleCorrectionPrefix(history, "");
        assertThat(copied).as("空 prefix 走入口早退：内容不变").hasSize(2);
        assertThat(copied).as("仍返回防御副本").isNotSameAs(history);
        assertThat(CorrectionPrefixes.historyWithSingleCorrectionPrefix(history, null))
                .as("null prefix 同样早退").hasSize(2);

        List<Message> prefixless = List.of(new UserMessage("q"), new AssistantMessage("没有前缀"));
        assertThat(textOf(CorrectionPrefixes.historyWithSingleCorrectionPrefix(prefixless, PREFIX), 1))
                .as("未带前缀的回答原样保留").isEqualTo("没有前缀");

        AssistantMessage withoutText = AssistantMessage.builder().content(null).build();
        List<Message> keptNullText = CorrectionPrefixes.historyWithSingleCorrectionPrefix(
                List.of(new UserMessage("q"), withoutText), PREFIX);
        assertThat(keptNullText).as("非空 prefix 下 text null 原样保留").hasSize(2);
        assertThat(keptNullText.get(1)).isSameAs(withoutText);

        List<Message> single = List.of(new UserMessage("q"), new AssistantMessage(PREFIX + "正文"));
        assertThat(textOf(CorrectionPrefixes.historyWithSingleCorrectionPrefix(single, PREFIX), 1))
                .as("已带一份前缀时保留该份").isEqualTo(PREFIX + "正文");

        List<Message> doubled = List.of(new UserMessage("q"),
                new AssistantMessage(PREFIX + PREFIX + "正文"));
        assertThat(textOf(CorrectionPrefixes.historyWithSingleCorrectionPrefix(doubled, PREFIX), 1))
                .as("重复前缀收敛为一份").isEqualTo(PREFIX + "正文");
    }

    private static String textOf(List<Message> messages, int index) {
        Message message = messages.get(index);
        assertThat(message).isInstanceOf(AssistantMessage.class);
        return ((AssistantMessage) message).getText();
    }

}
