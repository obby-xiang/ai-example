package com.example.configmgr.export.filter;

import com.example.configmgr.ai.form.FormOptionSourceRegistry;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.SlotDefinition.SlotField;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ExportFilterOptionServiceTest {

	@Test
	void failsClosedWhenProviderIsUnknownOrFails() {
		DefinitionCatalog catalog = () -> List.of(new SlotDefinition("DOC_TYPE", "单据类型", List.of(
				new SlotField("category", "单据分类", false, List.of("PURCHASE", "SALES")))));
		FormOptionSourceRegistry businessOptions = mock(FormOptionSourceRegistry.class);
		when(businessOptions.options("definitions", "GLOBAL")).thenReturn(List.of(
				Map.of("value", "CURRENCY", "label", "货币字典")));
		IllegalStateException failure = new IllegalStateException("option store unavailable");
		when(businessOptions.options("definition_fields", "DOC_TYPE")).thenThrow(failure);
		ExportFilterOptionService service = new ExportFilterOptionService(catalog, businessOptions, new TaxUnitCatalog());

		assertThat(service.options("static:DOC_TYPE.category")).containsExactly(
				Map.of("value", "PURCHASE", "label", "PURCHASE"),
				Map.of("value", "SALES", "label", "SALES"));
		assertThat(service.options("service:definitions:GLOBAL")).containsExactly(
				Map.of("value", "CURRENCY", "label", "货币字典"));
		assertThatThrownBy(() -> service.options("https://example.invalid/options"))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessage("Unknown export filter option provider");
		assertThatThrownBy(() -> service.options("static:DOC_TYPE.unknown"))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessage("Unknown export filter option provider");
		assertThatThrownBy(() -> service.options("service:definition_fields:DOC_TYPE")).isSameAs(failure);
	}

}
