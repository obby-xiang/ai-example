package com.example.configmgr.ai.web;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.session.AiConversationVersionException;
import com.example.configmgr.ai.session.AiSessionService;
import com.example.configmgr.ai.session.AiSessionService.Registration;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.common.ApiResponse;
import com.example.configmgr.common.ErrorBodyFactory;
import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.common.GlobalExceptionHandler;
import com.example.configmgr.common.id.IdGenerator;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.context.MessageSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * {@code POST /api/ai/session} 的单点契约：<b>后端发号</b>、<b>线上 sessionId 是十进制字符串</b>、
 * 并以<b>当前身份登记归属</b>；同身份毫秒撞号时<b>有界重取号</b>，重取到上界仍撞号则回 <b>503</b>
 * （不覆盖旧记录、不死循环）。
 *
 * <p>
 * 前端不再生成 sessionId：切换租户/用户后调用本接口取新号。号值量级可能超过 JS
 * 安全整数，响应经统一 mapper 序列化后 {@code sessionId} 是逐位保留的字符串，且只有这一个字段。
 */
class AiSessionControllerTest {

	@Test
	void createsTheSessionNumberOnTheBackendAndRegistersTheCurrentIdentity() throws Exception {
		IdGenerator generator = mock(IdGenerator.class);
		when(generator.nextId()).thenReturn(1_700_000_000_123L);
		AiSessionService sessions = mock(AiSessionService.class);
		when(sessions.register("1700000000123", 1L, 101L)).thenReturn(Registration.CREATED);
		AiSessionController controller = new AiSessionController(generator, sessions);

		ResponseEntity<ApiResponse<Map<String, Object>>> response;
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			response = controller.create();
		}

		long expectedId = 1_700_000_000_123L;
		ApiResponse<Map<String, Object>> body = response.getBody();
		assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
		assertThat(body).isNotNull();
		assertThat(body.isSuccess()).isTrue();
		assertThat(body.getData()).containsOnlyKeys("sessionId");
		assertThat(body.getData()).containsEntry("sessionId", expectedId);
		assertThat(serializedData(body)).as("线上 sessionId 是十进制字符串").isEqualTo("{\"sessionId\":\"1700000000123\"}");
		verify(generator).nextId();
		verify(sessions).register(Long.toString(expectedId), 1L, 101L);
		verifyNoMoreInteractions(generator, sessions);
	}

	/** 超过 JS 安全整数（2^53-1）的号必须逐位保留：线上是字符串，不是被舍入的 number。 */
	@Test
	void aSessionNumberBeyondTheJavaScriptSafeIntegerKeepsEveryDigitOnTheWire() throws Exception {
		long bigId = 9_007_199_254_740_993L;
		IdGenerator generator = mock(IdGenerator.class);
		when(generator.nextId()).thenReturn(bigId);
		AiSessionService sessions = mock(AiSessionService.class);
		when(sessions.register("9007199254740993", 1L, 101L)).thenReturn(Registration.CREATED);
		AiSessionController controller = new AiSessionController(generator, sessions);

		ResponseEntity<ApiResponse<Map<String, Object>>> response;
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			response = controller.create();
		}

		assertThat(response.getBody()).isNotNull();
		assertThat(serializedData(response.getBody())).isEqualTo("{\"sessionId\":\"9007199254740993\"}");
	}

	/** 同身份毫秒撞号 = 正常并发：重取一次号拿到新号即成功，旧记录不被覆盖（EXISTED 只续期）。 */
	@Test
	void aCollidingNumberIsRetriedWithinTheBoundAndTheFreshNumberIsReturned() {
		IdGenerator generator = mock(IdGenerator.class);
		when(generator.nextId()).thenReturn(1_700_000_000_123L, 1_700_000_000_124L);
		AiSessionService sessions = mock(AiSessionService.class);
		when(sessions.register("1700000000123", 1L, 101L)).thenReturn(Registration.EXISTED);
		when(sessions.register("1700000000124", 1L, 101L)).thenReturn(Registration.CREATED);
		AiSessionController controller = new AiSessionController(generator, sessions);

		ResponseEntity<ApiResponse<Map<String, Object>>> response;
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			response = controller.create();
		}

		assertThat(response.getStatusCode()).as("重取到的新号登记成功 ⇒ 200").isEqualTo(HttpStatus.OK);
		assertThat(response.getBody()).isNotNull();
		assertThat(response.getBody().getData()).containsOnlyKeys("sessionId");
		assertThat(response.getBody().getData()).containsEntry("sessionId", 1_700_000_000_124L);
		verify(generator, times(2)).nextId();
		verify(sessions).register("1700000000123", 1L, 101L);
		verify(sessions).register("1700000000124", 1L, 101L);
		verifyNoMoreInteractions(generator, sessions);
	}

	/** 连续撞号到上界仍不成功 ⇒ 503（有界：不得无限重取，也不得静默合并两条会话）。 */
	@Test
	void everyCollidingAttemptEndsIn503AfterTheBoundedNumberOfPulls() {
		IdGenerator generator = mock(IdGenerator.class);
		when(generator.nextId()).thenReturn(1_700_000_000_123L);
		AiSessionService sessions = mock(AiSessionService.class);
		when(sessions.register("1700000000123", 1L, 101L)).thenReturn(Registration.EXISTED);
		AiSessionController controller = new AiSessionController(generator, sessions);

		ResponseEntity<ApiResponse<Map<String, Object>>> response;
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(1L, 101L)) {
			response = controller.create();
		}

		assertThat(response.getStatusCode()).as("重取到上界仍撞号 ⇒ 503")
			.isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
		assertThat(response.getBody()).isNotNull();
		assertThat(response.getBody().isSuccess()).isFalse();
		assertThat(response.getBody().getCode()).isEqualTo(AiSessionController.SESSION_ID_UNAVAILABLE);
		assertThat(response.getBody().getData()).as("不得返回未登记的号").isNull();
		verify(generator, times(AiSessionController.SESSION_ID_ATTEMPTS)).nextId();
		verify(sessions, times(AiSessionController.SESSION_ID_ATTEMPTS)).register("1700000000123", 1L, 101L);
		verifyNoMoreInteractions(generator, sessions);
	}

	@Test
	void statusMapsConversationVersionFailuresToStableStatusAndCode() {
		AiSessionService sessions = mock(AiSessionService.class);
		when(sessions.status("1001")).thenThrow(AiConversationVersionException.unsupported("1001"));
		when(sessions.status("1002")).thenThrow(AiConversationVersionException.invalid("1002"));
		AiSessionController controller = new AiSessionController(mock(IdGenerator.class), sessions);

		ResponseEntity<ApiResponse<Map<String, Object>>> unsupported = controller.status("1001");
		assertThat(unsupported.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
		assertThat(unsupported.getBody()).isNotNull();
		assertThat(unsupported.getBody().isSuccess()).isFalse();
		assertThat(unsupported.getBody().getCode()).isEqualTo(ErrorCodes.AI_CONVERSATION_VERSION_UNSUPPORTED);

		ResponseEntity<ApiResponse<Map<String, Object>>> invalid = controller.status("1002");
		assertThat(invalid.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
		assertThat(invalid.getBody()).isNotNull();
		assertThat(invalid.getBody().isSuccess()).isFalse();
		assertThat(invalid.getBody().getCode()).isEqualTo(ErrorCodes.AI_CONVERSATION_VERSION_INVALID);
	}

	@Test
	void globalExceptionHandlerMapsConversationVersionExceptions() {
		DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
		GlobalExceptionHandler handler = new GlobalExceptionHandler(
				new ErrorBodyFactory(factory.getBeanProvider(MessageSource.class)));
		MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/ai/session/1001/status");

		ResponseEntity<?> unsupported = handler.handleAiConversationVersion(
				AiConversationVersionException.unsupported("1001"), request);
		assertThat(unsupported.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
		ApiResponse<?> unsupportedBody = (ApiResponse<?>) unsupported.getBody();
		assertThat(unsupportedBody).isNotNull();
		assertThat(unsupportedBody.getCode()).isEqualTo(ErrorCodes.AI_CONVERSATION_VERSION_UNSUPPORTED);

		ResponseEntity<?> invalid = handler.handleAiConversationVersion(
				AiConversationVersionException.invalid("1002"), request);
		assertThat(invalid.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
		ApiResponse<?> invalidBody = (ApiResponse<?>) invalid.getBody();
		assertThat(invalidBody).isNotNull();
		assertThat(invalidBody.getCode()).isEqualTo(ErrorCodes.AI_CONVERSATION_VERSION_INVALID);
	}

	private static String serializedData(ApiResponse<Map<String, Object>> body) throws Exception {
		return AiJsonUtils.OBJECT_MAPPER.writeValueAsString(body.getData());
	}

}
