package com.example.configmgr.export.filter;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TaxUnitCatalogTest {

    @Test
    void loadsExactFiveHundredSyntheticEnabledUnits() {
        TaxUnitCatalog catalog = new TaxUnitCatalog();
        List<TaxUnitOption> units = catalog.enabledUnits();
        List<String> territories = List.of("CN", "HK", "SG", "JP", "KR", "AU", "NZ", "IN", "GB", "DE",
                "FR", "NL", "ES", "IT", "SE", "CH", "US", "CA", "AE", "BR");
        Set<String> codes = new HashSet<>();
        Set<String> names = new HashSet<>();
        Set<String> aliases = new HashSet<>();

        assertThat(units).hasSize(500);
        for (int index = 0; index < units.size(); index++) {
            String sequence = String.format("%04d", index + 1);
            TaxUnitOption unit = units.get(index);
            assertThat(unit.taxCalcCommunityCode()).isEqualTo("TU" + sequence);
            assertThat(unit.taxCalcCommunityName()).isEqualTo("Synthetic Tax Unit " + sequence);
            assertThat(unit.taxCalcCommunityNameAlias()).isEqualTo("示例计税单元" + sequence);
            assertThat(unit.territoryCode()).isEqualTo(territories.get(index % territories.size()));
            assertThat(unit.enableFlag()).isEqualTo("Y");
            assertThat(unit.effectiveDate()).isEqualTo("2026-01-01");
            assertThat(unit.disableDate()).isEmpty();
            assertThat(codes.add(unit.taxCalcCommunityCode())).isTrue();
            assertThat(names.add(unit.taxCalcCommunityName())).isTrue();
            assertThat(aliases.add(unit.taxCalcCommunityNameAlias())).isTrue();
        }
        assertThat(codes).hasSize(500);
        assertThat(names).hasSize(500);
        assertThat(aliases).hasSize(500);
        assertThatThrownBy(() -> units.add(units.getFirst())).isInstanceOf(UnsupportedOperationException.class);
    }
}
