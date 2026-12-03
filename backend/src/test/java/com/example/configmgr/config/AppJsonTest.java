package com.example.configmgr.config;

import com.example.configmgr.ai.run.FrameSizeLimiter;
import com.example.configmgr.ai.run.SseChatEmitter;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;

import java.lang.reflect.Field;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class AppJsonTest {

	record Longs(Long boxed, long primitive, Long small) {
	}

	record Event(String id, LocalDateTime at, Long big) {
	}

	record AnnotatedId(@com.fasterxml.jackson.annotation.JsonFormat(shape = com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING) Long id) {
	}

	@Test
	void allLongsSerializeAsDecimalStringsAndReadBack() throws Exception {
		String json = AppJson.MAPPER.writeValueAsString(new Longs(9007199254740992L, 9007199254740993L, 42L));
		JsonNode node = AppJson.MAPPER.readTree(json);

		assertThat(node.get("boxed").isTextual()).isTrue();
		assertThat(node.get("boxed").asText()).isEqualTo("9007199254740992");
		assertThat(node.get("primitive").isTextual()).isTrue();
		assertThat(node.get("primitive").asText()).isEqualTo("9007199254740993");
		assertThat(node.get("small").isTextual()).isTrue();
		assertThat(node.get("small").asText()).isEqualTo("42");

		Longs back = AppJson.MAPPER.readValue(json, Longs.class);
		assertThat(back.boxed()).isEqualTo(9007199254740992L);
		assertThat(back.primitive()).isEqualTo(9007199254740993L);
		assertThat(back.small()).isEqualTo(42L);
	}

	@Test
	void isoDateTimeAndInternalJsonRoundTrip() throws Exception {
		LocalDateTime at = LocalDateTime.of(2026, 12, 3, 10, 30, 0);
		String json = AppJson.MAPPER.writeValueAsString(new Event("r-1", at, 9007199254740993L));
		JsonNode node = AppJson.MAPPER.readTree(json);

		assertThat(node.get("at").isTextual()).isTrue();
		assertThat(node.get("at").asText()).startsWith("2026-12-03T10:30");
		assertThat(node.get("big").asText()).isEqualTo("9007199254740993");

		Event back = AppJson.MAPPER.readValue(json, Event.class);
		assertThat(back.at()).isEqualTo(at);
		assertThat(back.big()).isEqualTo(9007199254740993L);
	}

	@Test
	void jsonFormatStringStillWinsForSmallIds() throws Exception {
		String json = AppJson.MAPPER.writeValueAsString(new AnnotatedId(42L));
		JsonNode node = AppJson.MAPPER.readTree(json);

		assertThat(node.get("id").isTextual()).isTrue();
		assertThat(node.get("id").asText()).isEqualTo("42");
	}

	@Test
	void legacyCanonicalWriterKeepsNumbersForOldFingerprints() throws Exception {
		String json = AppJson.legacyCanonicalWriter().writeValueAsString(new Longs(9007199254740992L, 7L, 42L));
		JsonNode node = AppJson.MAPPER.readTree(json);

		assertThat(node.get("boxed").isNumber()).isTrue();
		assertThat(node.get("boxed").asLong()).isEqualTo(9007199254740992L);
		assertThat(node.get("primitive").isNumber()).isTrue();
		assertThat(node.get("primitive").asLong()).isEqualTo(7L);
		assertThat(node.get("small").isNumber()).isTrue();
		assertThat(node.get("small").asLong()).isEqualTo(42L);
	}

	@Test
	void springMvcConverterUsesAppJsonMapper() {
		List<HttpMessageConverter<?>> converters = new ArrayList<>();
		new AppJsonWebConfig().extendMessageConverters(converters);

		assertThat(converters).hasSize(1);
		assertThat(((MappingJackson2HttpMessageConverter) converters.get(0)).getObjectMapper())
				.isSameAs(AppJson.MAPPER);
	}

	@Test
	void sseEmitterUsesAppJsonMapper() throws Exception {
		SseChatEmitter emitter = new SseChatEmitter("run-1", null, null, null, 8,
				FrameSizeLimiter.MIN_FRAME_BYTES, null, null, null, null);
		Field field = SseChatEmitter.class.getDeclaredField("objectMapper");
		field.setAccessible(true);

		assertThat(field.get(emitter)).isSameAs(AppJson.MAPPER);
	}
}
