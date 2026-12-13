package com.example.configmgr.ai.run;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.ListOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P01-G1 C16：{@link RunStore#ledger(String)} 的 null/empty 早退改为
 * {@code CollectionUtils.isEmpty(raw)} 后，三种回包（null、空表、单条合法 JSON）结果不变。
 */
class RunStoreLedgerNullnessTest {

    @Test
    void ledgerRangeNullAndEmptyBothYieldNoRecordsAndOneJsonYieldsOneRecord() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ListOperations<String, String> listOps = mock(ListOperations.class);
        when(redis.opsForList()).thenReturn(listOps);
        RunStore store = new RunStore(redis, new AiProperties());

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
            when(listOps.range(anyString(), eq(0L), eq(-1L))).thenReturn(null);
            assertThat(store.ledger(TestRunIds.of("conv-ledger-null", "ledger-null")))
                    .as("range 返回 null → 空").isEmpty();

            when(listOps.range(anyString(), eq(0L), eq(-1L))).thenReturn(List.of());
            assertThat(store.ledger(TestRunIds.of("conv-ledger-empty", "ledger-empty")))
                    .as("range 返回空表 → 空").isEmpty();

            when(listOps.range(anyString(), eq(0L), eq(-1L)))
                    .thenReturn(List.of("{\"toolCallId\":\"call-1\"}"));
            assertThat(store.ledger(TestRunIds.of("conv-ledger-one", "ledger-one"))).singleElement()
                    .satisfies(record -> assertThat(record).containsEntry("toolCallId", "call-1"));
        }
    }

}
