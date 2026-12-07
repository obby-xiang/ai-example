package com.example.configmgr.export.filter;

import com.example.configmgr.ai.form.FormOptionSourceRegistry;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.SlotDefinition.SlotField;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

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

	@Test
	void toleratesNullDefinitionFieldsAndStillResolvesTheServiceProvider() {
		SlotDefinition definition = mock(SlotDefinition.class);
		when(definition.code()).thenReturn("DOC_TYPE");
		when(definition.fields()).thenReturn(null);
		DefinitionCatalog catalog = () -> List.of(definition);
		FormOptionSourceRegistry businessOptions = mock(FormOptionSourceRegistry.class);
		Map<String, String> option = Map.of("value", "PURCHASE", "label", "采购");
		when(businessOptions.options("definition_fields", "DOC_TYPE")).thenReturn(List.of(option));
		ExportFilterOptionService service = new ExportFilterOptionService(catalog, businessOptions, new TaxUnitCatalog());

		assertThat(service.options("service:definition_fields:DOC_TYPE")).containsExactly(option);
		assertThatThrownBy(() -> service.options("static:DOC_TYPE.any"))
				.isInstanceOf(IllegalArgumentException.class)
				.hasMessage("Unknown export filter option provider");
	}

	@Test
	void resolvesServiceDefinitionProvidersWithoutReadingCatalog() {
		DefinitionCatalog catalog = () -> {
			throw new AssertionError("catalog must not be read for service:definitions:*");
		};
		FormOptionSourceRegistry businessOptions = mock(FormOptionSourceRegistry.class);
		Map<String, String> option = Map.of("value", "CURRENCY", "label", "货币字典");
		when(businessOptions.options("definitions", "GLOBAL")).thenReturn(List.of(option));
		ExportFilterOptionService service = new ExportFilterOptionService(catalog, businessOptions, new TaxUnitCatalog());

		assertThat(service.options("service:definitions:GLOBAL")).containsExactly(option);
	}

	@Test
	void readsTheDynamicCatalogOnEveryOptionRequest() {
		AtomicReference<List<SlotField>> fields = new AtomicReference<>(List.of(
				new SlotField("category", "单据分类", false, List.of("PURCHASE"))));
		DefinitionCatalog catalog = () -> List.of(new SlotDefinition("DOC_TYPE", "单据类型", fields.get()));
		ExportFilterOptionService service = new ExportFilterOptionService(catalog,
				mock(FormOptionSourceRegistry.class), new TaxUnitCatalog());

		assertThat(service.options("static:DOC_TYPE.category")).containsExactly(
				Map.of("value", "PURCHASE", "label", "PURCHASE"));
		fields.set(List.of(new SlotField("category", "单据分类", false, List.of("SALES"))));
		assertThat(service.options("static:DOC_TYPE.category")).containsExactly(
				Map.of("value", "SALES", "label", "SALES"));
	}

	@Test
	void staticProviderRejectsNullValuesAndNullElements() {
		assertThatThrownBy(() -> new StaticExportFilterOptionProvider(null))
				.isInstanceOf(NullPointerException.class);
		List<String> withNull = new ArrayList<>();
		withNull.add("PURCHASE");
		withNull.add(null);
		assertThatThrownBy(() -> new StaticExportFilterOptionProvider(withNull))
				.isInstanceOf(NullPointerException.class);
		assertThat(new StaticExportFilterOptionProvider(List.of("PURCHASE", "SALES")).options())
				.containsExactly(
						Map.of("value", "PURCHASE", "label", "PURCHASE"),
						Map.of("value", "SALES", "label", "SALES"));
	}

}
