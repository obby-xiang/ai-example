package com.example.configmgr.export.filter;

import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.SlotDefinition.SlotField;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ExportFilterSchemaServiceTest {

	@Test
	void declaresOnlySupportedAndCommonFilters() {
		DefinitionCatalog catalog = () -> List.of(
				new SlotDefinition("CURRENCY", "货币字典", List.of(
						new SlotField("code", "货币代码", true, List.of()),
						new SlotField("name", "货币名称", false, List.of()),
						new SlotField("exchangeRate", "对人民币汇率", false, List.of()))),
				new SlotDefinition("DOC_TYPE", "单据类型", List.of(
						new SlotField("code", "单据编码", true, List.of()),
						new SlotField("category", "单据分类", false, List.of("PURCHASE", "SALES")))),
				new SlotDefinition("TAX_RATE", "税率配置", List.of(
						new SlotField("taxType", "税种类型", false, List.of("VAT", "SERVICE")))),
				new SlotDefinition("APPROVE_ROLE", "审批角色", List.of(
						new SlotField("code", "角色编码", true, List.of()),
						new SlotField("name", "角色名称", false, List.of()))));
		ExportFilterSchemaService service = new ExportFilterSchemaService(catalog);

		assertThat(service.schemaFor("CURRENCY")).containsExactly(
				new ExportFilterDefinition("code", "货币代码", ExportFilterControl.EXACT_TEXT, null, false),
				new ExportFilterDefinition("name", "货币名称", ExportFilterControl.FUZZY_TEXT, null, false));
		assertThat(service.schemaFor("CURRENCY")).allMatch(filter -> !filter.required());
		assertThat(service.schemaFor("DOC_TYPE")).containsExactly(
				new ExportFilterDefinition("code", "单据编码", ExportFilterControl.EXACT_TEXT, null, false),
				new ExportFilterDefinition("category", "单据分类", ExportFilterControl.SINGLE_SELECT,
						"static:DOC_TYPE.category", false));
		assertThat(service.schemaFor("TAX_RATE")).containsExactly(
				new ExportFilterDefinition("taxType", "税种类型", ExportFilterControl.MULTI_SELECT,
						"static:TAX_RATE.taxType", false));
		assertThat(service.schemaFor("APPROVE_ROLE")).isEmpty();
		assertThat(service.schemaFor("UNKNOWN")).isEmpty();
		assertThat(service.defaultDefCodes()).containsExactly("CURRENCY");
		assertThat(ExportFilterControl.values()).containsExactly(ExportFilterControl.EXACT_TEXT,
				ExportFilterControl.FUZZY_TEXT, ExportFilterControl.SINGLE_SELECT,
				ExportFilterControl.MULTI_SELECT);
	}

}
