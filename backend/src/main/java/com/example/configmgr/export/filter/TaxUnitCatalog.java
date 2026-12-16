package com.example.configmgr.export.filter;

import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.ObjectUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.commons.lang3.Strings;
import org.springframework.core.io.ClassPathResource;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

@Component
public class TaxUnitCatalog {

    public static final String COMMON_FIELD_CODE = "taxCalcCommunityCode";

    private static final String HEADER = "taxCalcCommunityCode,taxCalcCommunityName,taxCalcCommunityNameAlias,"
            + "territoryCode,enableFlag,effectiveDate,disableDate";
    private static final List<String> TERRITORIES = List.of("CN", "HK", "SG", "JP", "KR", "AU", "NZ", "IN", "GB", "DE",
            "FR", "NL", "ES", "IT", "SE", "CH", "US", "CA", "AE", "BR");

    private final List<TaxUnitOption> enabledUnits;
    private final Set<String> enabledCodes;

    public TaxUnitCatalog() {
        this.enabledUnits = load();
        this.enabledCodes = this.enabledUnits.stream()
                .map(TaxUnitOption::taxCalcCommunityCode)
                .collect(Collectors.toUnmodifiableSet());
    }

    public List<TaxUnitOption> enabledUnits() {
        return this.enabledUnits;
    }

    public void assertEnabledCodes(@NonNull Collection<String> selected) {
        for (String code : selected) {
            if (!this.enabledCodes.contains(code)) {
                throw new IllegalArgumentException("Unknown or disabled tax unit code");
            }
        }
    }

    private List<TaxUnitOption> load() {
        ClassPathResource resource = new ClassPathResource("seed/htax-tax-units.csv");
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(resource.getInputStream(), StandardCharsets.UTF_8))) {
            if (ObjectUtils.notEqual(HEADER, reader.readLine())) {
                throw new IllegalStateException("Tax unit seed header is invalid");
            }
            List<TaxUnitOption> units = new ArrayList<>(500);
            String line;
            while ((line = reader.readLine()) != null) {
                if (CollectionUtils.size(units) >= 500) {
                    throw new IllegalStateException("Tax unit seed exceeds 500 rows");
                }
                units.add(parse(line, CollectionUtils.size(units)));
            }
            if (CollectionUtils.size(units) != 500) {
                throw new IllegalStateException("Tax unit seed must contain exactly 500 rows");
            }
            validateUnique(units);
            return List.copyOf(units);
        } catch (IOException | RuntimeException ex) {
            throw new IllegalStateException("Could not load the tax unit catalog", ex);
        }
    }

    private TaxUnitOption parse(String line, int index) {
        String[] columns = StringUtils.splitPreserveAllTokens(line, ',');
        if (ArrayUtils.getLength(columns) != 7) {
            throw new IllegalStateException("Tax unit seed row must contain seven columns");
        }
        String sequence = String.format(Locale.ROOT, "%04d", index + 1);
        TaxUnitOption unit = new TaxUnitOption(columns[0], columns[1], columns[2], columns[3], columns[4], columns[5],
                columns[6]);
        boolean valid = Strings.CS.equals(unit.taxCalcCommunityCode(), sequence)
                && Strings.CS.equals(unit.taxCalcCommunityName(), "Synthetic Tax Unit " + sequence)
                && Strings.CS.equals(unit.taxCalcCommunityNameAlias(), "示例计税单元" + sequence)
                && Strings.CS.equals(unit.territoryCode(),
                TERRITORIES.get(index % CollectionUtils.size(TERRITORIES)))
                && Strings.CS.equals(unit.enableFlag(), "Y")
                && Strings.CS.equals(unit.effectiveDate(), "2026-01-01")
                && StringUtils.isEmpty(unit.disableDate());
        if (!valid) {
            throw new IllegalStateException("Tax unit seed row does not match the approved synthetic catalog");
        }
        return unit;
    }

    private void validateUnique(List<TaxUnitOption> units) {
        Set<String> codes = new HashSet<>();
        Set<String> names = new HashSet<>();
        Set<String> aliases = new HashSet<>();
        for (TaxUnitOption unit : units) {
            if (!codes.add(unit.taxCalcCommunityCode()) || !names.add(unit.taxCalcCommunityName())
                    || !aliases.add(unit.taxCalcCommunityNameAlias())) {
                throw new IllegalStateException("Tax unit seed codes, names and aliases must be unique");
            }
        }
    }
}
