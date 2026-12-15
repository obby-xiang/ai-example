package com.example.configmgr.export.filter;

import com.example.configmgr.ai.form.FormOptionSourceRegistry;
import com.example.configmgr.ai.slot.DefinitionCatalog;
import com.example.configmgr.ai.slot.SlotDefinition;
import com.example.configmgr.ai.slot.SlotDefinition.SlotField;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Objects;

@Service
public class ExportFilterOptionService {

    private static final List<String> SERVICE_DEFINITION_LEVELS = List.of("GLOBAL", "COUNTRY", "TAX_UNIT");

    private final DefinitionCatalog catalog;

    private final FormOptionSourceRegistry businessOptions;

    private final TaxUnitCatalog taxUnitCatalog;

    public ExportFilterOptionService(@NonNull DefinitionCatalog catalog,
                                     @NonNull FormOptionSourceRegistry businessOptions,
                                     @NonNull TaxUnitCatalog taxUnitCatalog) {
        this.catalog = Objects.requireNonNull(catalog, "catalog");
        this.businessOptions = Objects.requireNonNull(businessOptions, "businessOptions");
        this.taxUnitCatalog = Objects.requireNonNull(taxUnitCatalog, "taxUnitCatalog");
    }

    public List<TaxUnitOption> taxUnits() {
        return this.taxUnitCatalog.enabledUnits();
    }

    public void assertTaxUnitsAllowed(List<String> selected) {
        this.taxUnitCatalog.assertEnabledCodes(selected);
    }

    public List<Map<String, String>> options(@NonNull String providerKey) {
        Objects.requireNonNull(providerKey, "providerKey");
        ExportFilterOptionProvider provider = resolveProvider(providerKey);
        if (provider == null) {
            throw new IllegalArgumentException("Unknown export filter option provider");
        }
        return provider.options();
    }

    private ExportFilterOptionProvider resolveProvider(String providerKey) {
        if (StringUtils.isBlank(providerKey)) {
            return null;
        }
        ExportFilterOptionProvider service = serviceDefinitionProvider(providerKey);
        if (service != null) {
            return service;
        }
        for (SlotDefinition definition : CollectionUtils.emptyIfNull(this.catalog.list())) {
            if (definition == null) {
                continue;
            }
            if (Strings.CS.equals(providerKey, "service:definition_fields:" + definition.code())) {
                String defCode = definition.code();
                return () -> this.businessOptions.options("definition_fields", defCode);
            }
            ExportFilterOptionProvider staticProvider = staticFieldProvider(definition, providerKey);
            if (staticProvider != null) {
                return staticProvider;
            }
        }
        return null;
    }

    private ExportFilterOptionProvider serviceDefinitionProvider(String providerKey) {
        for (String level : SERVICE_DEFINITION_LEVELS) {
            if (Strings.CS.equals(providerKey, "service:definitions:" + level)) {
                return () -> this.businessOptions.options("definitions", level);
            }
        }
        return null;
    }

    private static ExportFilterOptionProvider staticFieldProvider(SlotDefinition definition, String providerKey) {
        for (SlotField field : CollectionUtils.emptyIfNull(definition.fields())) {
            if (field == null || CollectionUtils.isEmpty(field.optionValues())) {
                continue;
            }
            if (Strings.CS.equals(providerKey, "static:" + definition.code() + "." + field.code())) {
                return new StaticExportFilterOptionProvider(field.optionValues());
            }
        }
        return null;
    }

}
