package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.memory.MessageJsonCodec;
import com.example.configmgr.ai.run.CancellationRegistry;
import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.run.RunRegistry;
import com.example.configmgr.ai.run.RunSnapshot;
import com.example.configmgr.ai.run.RunStore;
import com.example.configmgr.ai.run.ToolActivityBeacon;
import com.example.configmgr.ai.tool.AiToolNames;
import com.example.configmgr.ai.tool.ToolRegistry;
import com.example.configmgr.ai.tool.ToolResultEnvelope;
import com.example.configmgr.ai.tool.ToolResultLimiter;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportJobInput;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * B3d integrity：用户编辑 input 必须在 write/confirm 前核对 pending taskId 与当前草案 revision/fingerprint。
 */
class SpToolCallingManagerEditedExportInputTest {

    private static final String RUN_ID = "1001.<run>";
    private static final String SESSION_ID = "1001";
    private static final String CALL_ID = "call-export";
    private static final long TASK_ID = 7L;

    private final RunStore store = mock(RunStore.class);
    private final ExportFilterDraftStore drafts = mock(ExportFilterDraftStore.class);
    private final ToolPreflightService preflight = mock(ToolPreflightService.class);
    private final List<ExportJobInput.Item> items = List.of(new ExportJobInput.Item("DEF", Map.of()));
    private final ExportFilterDraftStore.Draft current = new ExportFilterDraftStore.Draft(items, 5L);

    private SpToolCallingManager manager;
    private PendingToolCall pending;

    @BeforeEach
    void setUp() {
        RunSnapshot snapshot = new RunSnapshot();
        snapshot.setRunId(RUN_ID);
        snapshot.setSessionId(SESSION_ID);
        when(this.store.get(RUN_ID)).thenReturn(snapshot);
        this.manager = SpToolCallingManagerTestFactory.create(this.store, mock(RunRegistry.class), mock(ConfirmGate.class),
                mock(ToolRegistry.class), new MessageJsonCodec(), mock(ToolActivityBeacon.class),
                mock(CancellationRegistry.class), new ToolResultLimiter(new com.example.configmgr.ai.config.AiProperties()),
                List.of(), this.preflight);
        this.manager.setExportFilterDraftStore(this.drafts);
        this.pending = new PendingToolCall();
        this.pending.setToolCallId(CALL_ID);
        this.pending.setName(AiToolNames.START_EXPORT);
        this.pending.setKind(PendingToolCall.KIND_CONFIRM);
        this.pending.setStatus(PendingToolCall.REJECTED);
        this.pending.setResultText("done");
        this.pending.setArguments("{\"taskId\":" + TASK_ID + "}");
    }

    @Test
    void crossTaskEditedInputIsRejectedBeforeWrite() {
        ExportJobInput input = input(TASK_ID + 1, 5L, "fp");

        assertThatThrownBy(() -> this.manager.resolvePending(RUN_ID, null, this.pending, input))
                .isInstanceOf(AiStateUnavailableException.class);

        verify(this.drafts, never()).write(anyString(), anyString(), any());
    }

    @Test
    void staleRevisionEditedInputIsRejectedBeforeWrite() {
        when(this.drafts.read(SESSION_ID, RUN_ID)).thenReturn(this.current);
        ExportJobInput input = input(TASK_ID, 4L, fingerprint(this.current));

        assertThatThrownBy(() -> this.manager.resolvePending(RUN_ID, null, this.pending, input))
                .isInstanceOf(AiStateUnavailableException.class);

        verify(this.drafts, never()).write(anyString(), anyString(), any());
    }

    @Test
    void wrongFingerprintEditedInputIsRejectedBeforeWrite() {
        when(this.drafts.read(SESSION_ID, RUN_ID)).thenReturn(this.current);
        ExportJobInput input = input(TASK_ID, 5L, "bad-fingerprint");

        assertThatThrownBy(() -> this.manager.resolvePending(RUN_ID, null, this.pending, input))
                .isInstanceOf(AiStateUnavailableException.class);

        verify(this.drafts, never()).write(anyString(), anyString(), any());
    }

    @Test
    void completeInputStillWritesConfirmsAndRefreshes() {
        when(this.drafts.read(SESSION_ID, RUN_ID)).thenReturn(this.current);
        ExportFilterDraftStore.Draft next = new ExportFilterDraftStore.Draft(items, 6L);
        when(this.drafts.write(SESSION_ID, RUN_ID, items)).thenReturn(next);
        when(this.drafts.confirm(SESSION_ID, RUN_ID, CALL_ID)).thenReturn(next);
        ExportJobInput input = input(TASK_ID, 5L, fingerprint(this.current));

        String result = this.manager.resolvePending(RUN_ID, null, this.pending, input);

        ToolResultEnvelope envelope = ToolResultEnvelope.fromJson(result);
        assertThat(envelope).isNotNull();
        assertThat(envelope.message()).isEqualTo("done");
        assertThat(envelope.code()).isEqualTo("REJECTED");
        verify(this.drafts).write(SESSION_ID, RUN_ID, items);
        verify(this.drafts).confirm(SESSION_ID, RUN_ID, CALL_ID);
        verify(this.preflight).refreshConfirmedExport(eq(this.pending), any(), eq(next), any());
    }

    private ExportJobInput input(long taskId, long revision, String fingerprint) {
        return new ExportJobInput(taskId, this.items, revision, fingerprint);
    }

    private static String fingerprint(ExportFilterDraftStore.Draft draft) {
        return ToolPreflightService.confirmedExportInput(TASK_ID, draft).fingerprint();
    }
}
