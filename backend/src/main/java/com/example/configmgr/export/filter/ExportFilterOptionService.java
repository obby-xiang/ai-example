package com.example.configmgr.export.filter;

import com.example.configmgr.ai.form.FormOptionSourceRegistry;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.SlotDefinition.SlotField;
import lombok.NonNull;
import org.apache.commons.collections4.CollectionUtils;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Service
public class ExportFilterOptionService {

    private final DefinitionCatalog catalog;

    private final FormOptionSourceRegistry businessOptions;

    private final TaxUnitCatalog taxUnitCatalog;

    public ExportFilterOptionService(@NonNull DefinitionCatalog catalog,
                                     @NonNull FormOptionSourceRegistry businessOptions,
                                     @NonNull TaxUnitCatalog taxUnitCatalog) {
        this.catalog = catalog;
        this.businessOptions = businessOptions;
        this.taxUnitCatalog = taxUnitCatalog;
    }

    public List<TaxUnitOption> taxUnits() {
        return this.taxUnitCatalog.enabledUnits();
    }

    public void assertTaxUnitsAllowed(List<String> selected) {
        this.taxUnitCatalog.assertEnabledCodes(selected);
    }

    public List<Map<String, String>> options(@NonNull String providerKey) {
        ExportFilterOptionProvider provider = providers().get(providerKey);
        if (provider == null) {
            throw new IllegalArgumentException("Unknown export filter option provider");
        }
        return provider.options();
    }

    private Map<String, ExportFilterOptionProvider> providers() {
        Map<String, ExportFilterOptionProvider> registered = new LinkedHashMap<>();
        registerDefinitionProviders(registered, this.catalog.list(), this.businessOptions);
        for (String level : List.of("GLOBAL", "COUNTRY", "TAX_UNIT")) {
            registered.put("service:definitions:" + level,
                    () -> this.businessOptions.options("definitions", level));
        }
        return Map.copyOf(registered);
    }

    private void registerDefinitionProviders(Map<String, ExportFilterOptionProvider> registered,
                                             List<SlotDefinition> definitions, FormOptionSourceRegistry businessOptions) {
        if (CollectionUtils.isEmpty(definitions)) {
            return;
        }
        for (SlotDefinition definition : definitions) {
            String defCode = definition.code();
            registered.put("service:definition_fields:" + defCode,
                    () -> businessOptions.options("definition_fields", defCode));
            for (SlotField field : definition.fields()) {
                registerStaticProvider(registered, defCode, field);
            }
        }
    }

    private void registerStaticProvider(Map<String, ExportFilterOptionProvider> registered, String defCode,
                                        SlotField field) {
        if (CollectionUtils.isNotEmpty(field.optionValues())) {
            registered.put("static:" + defCode + "." + field.code(),
                    new StaticExportFilterOptionProvider(field.optionValues()));
        }
    }

}
