package com.example.configmgr.export.filter;

import com.example.configmgr.ai.gate.ToolPreflightService;
import com.example.configmgr.config.AppJson;
import org.apache.commons.codec.digest.DigestUtils;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LegacyExportInputCompatibilityTest {

	@Test
	void oldNumberPayloadStillReadsAndFingerprintsIdentically() throws Exception {
		String oldJson = """
				{"taskId":5,"items":[{"defCode":"cny","conditions":{"minAmount":9007199254740993}}],
				 "revision":3,"fingerprint":"ignored"}
				""";
		ExportJobInput input = AppJson.MAPPER.readValue(oldJson, ExportJobInput.class);

		String canonical = AppJson.legacyCanonicalWriter().writeValueAsString(input.items());
		assertThat(canonical).isEqualTo("[{\"defCode\":\"cny\",\"conditions\":{\"minAmount\":9007199254740993}}]");

		String expected = "sha256:" + DigestUtils.sha256Hex(input.taskId() + "\n" + canonical);
		assertThat(ToolPreflightService.exportFingerprint(input.taskId(), input.items())).isEqualTo(expected);
	}
}
