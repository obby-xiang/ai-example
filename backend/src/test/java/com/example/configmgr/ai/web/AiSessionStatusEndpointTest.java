package com.example.configmgr.ai.web;

import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.common.AiStateUnavailableException;
import com.example.configmgr.common.ApiResponse;
import com.example.configmgr.common.id.IdGenerator;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@code GET /api/ai/session/{sessionId}/status} 的响应映射：
 * 三态 200、Redis 异常 503（不冒充过期）、非法 id 400。
 */
class AiSessionStatusEndpointTest {

	private final AiSessionService sessionService = mock(AiSessionService.class);

	private final AiSessionController controller = new AiSessionController(mock(IdGenerator.class), this.sessionService);

	@Test
	@SuppressWarnings("unchecked")
	void mapsThreeStatesAndFailureWithoutPretendingExpiry() {
		when(this.sessionService.status("1001")).thenReturn(AiSessionService.SessionState.ALIVE);
		ResponseEntity<ApiResponse<Map<String, Object>>> alive = this.controller.status("1001");
		assertThat(alive.getStatusCode()).isEqualTo(HttpStatus.OK);
		assertThat(alive.getBody().getData()).containsEntry("state", "ALIVE");

		when(this.sessionService.status("1002")).thenReturn(AiSessionService.SessionState.EXPIRED);
		assertThat(this.controller.status("1002").getBody().getData()).containsEntry("state", "EXPIRED");

		when(this.sessionService.status("1003")).thenReturn(AiSessionService.SessionState.PURGED);
		assertThat(this.controller.status("1003").getBody().getData()).containsEntry("state", "PURGED");

		when(this.sessionService.status("1004")).thenThrow(new AiStateUnavailableException("redis down"));
		ResponseEntity<ApiResponse<Map<String, Object>>> unavailable = this.controller.status("1004");
		assertThat(unavailable.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
		assertThat(unavailable.getBody().getCode()).isEqualTo("AI_REDIS_UNAVAILABLE");

		assertThat(this.controller.status("abc").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
	}

}
