package com.example.configmgr.export.filter;

import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;
import org.mockito.Mockito;
import org.springframework.core.io.ClassPathResource;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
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
            assertThat(unit.taxCalcCommunityCode()).isEqualTo(sequence);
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

    @Test
    void emptySelectionSucceedsButUnknownCodesStillFail() {
        TaxUnitCatalog catalog = new TaxUnitCatalog();

        assertThatCode(() -> catalog.assertEnabledCodes(List.of())).doesNotThrowAnyException();
        assertThatThrownBy(() -> catalog.assertEnabledCodes(List.of("9999")))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void nullSelectionIsRejectedInsteadOfTreatedAsAnExplicitEmptySelection() {
        TaxUnitCatalog catalog = new TaxUnitCatalog();

        assertThatThrownBy(() -> catalog.assertEnabledCodes(null))
            .isInstanceOf(NullPointerException.class)
            .hasMessageContaining("selected");
    }

    @Test
    void loadRejectsInvalidHeaderAndWrongRowCounts() {
        assertThatThrownBy(() -> catalogFromCsv(csv("taxCalcCommunityCode,taxCalcCommunityName", 500)))
            .isInstanceOf(IllegalStateException.class)
            .hasStackTraceContaining("header is invalid");

        assertThatThrownBy(() -> catalogFromCsv(csv(HEADER, 499)))
            .isInstanceOf(IllegalStateException.class)
            .hasStackTraceContaining("exactly 500 rows");

        assertThatThrownBy(() -> catalogFromCsv(csv(HEADER, 501)))
            .isInstanceOf(IllegalStateException.class)
            .hasStackTraceContaining("exceeds 500 rows");
    }

    @Test
    void loadRejectsMalformedRows() {
        String sixColumns = HEADER + "\n0001,name,alias,CN,Y,2026-01-01\n";
        assertThatThrownBy(() -> catalogFromCsv(sixColumns))
            .isInstanceOf(IllegalStateException.class)
            .hasStackTraceContaining("seven columns");

        String wrongContent = HEADER + "\n9999,Synthetic Tax Unit 9999,示例计税单元9999,CN,Y,2026-01-01,\n";
        assertThatThrownBy(() -> catalogFromCsv(wrongContent))
            .isInstanceOf(IllegalStateException.class)
            .hasStackTraceContaining("does not match the approved synthetic catalog");
    }

    @Test
    void loadRejectsCsvContainingDuplicateCodes() {
        String duplicateCsv = HEADER + "\n" + validRow(0) + "\n" + validRow(0) + "\n";

        assertThatThrownBy(() -> catalogFromCsv(duplicateCsv))
            .isInstanceOf(IllegalStateException.class)
            .hasStackTraceContaining("does not match the approved synthetic catalog");
    }

    @Test
    void validateUniqueRejectsDuplicateCodeNameOrAlias() {
        TaxUnitCatalog catalog = new TaxUnitCatalog();

        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(catalog, "validateUnique",
                List.of(option("0001", "Name A", "Alias A"), option("0001", "Name B", "Alias B"))))
            .as("重复 code：name/alias 均不同")
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("must be unique");

        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(catalog, "validateUnique",
                List.of(option("0001", "Name A", "Alias A"), option("0002", "Name A", "Alias B"))))
            .as("重复 name：code/alias 均不同")
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("must be unique");

        assertThatThrownBy(() -> ReflectionTestUtils.invokeMethod(catalog, "validateUnique",
                List.of(option("0001", "Name A", "Alias A"), option("0002", "Name B", "Alias A"))))
            .as("重复 alias：code/name 均不同")
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("must be unique");
    }

    private static TaxUnitOption option(String code, String name, String alias) {
        return new TaxUnitOption(code, name, alias, "CN", "Y", "2026-01-01", "");
    }

    private static final String HEADER = "taxCalcCommunityCode,taxCalcCommunityName,taxCalcCommunityNameAlias,"
            + "territoryCode,enableFlag,effectiveDate,disableDate";

    private static final List<String> TERRITORIES = List.of("CN", "HK", "SG", "JP", "KR", "AU", "NZ", "IN", "GB", "DE",
            "FR", "NL", "ES", "IT", "SE", "CH", "US", "CA", "AE", "BR");

    private static String csv(String header, int dataRows) {
        StringBuilder builder = new StringBuilder(header).append('\n');
        for (int index = 0; index < dataRows; index++) {
            builder.append(validRow(index)).append('\n');
        }
        return builder.toString();
    }

    private static String validRow(int index) {
        String sequence = String.format("%04d", index + 1);
        return sequence + ",Synthetic Tax Unit " + sequence + ",示例计税单元" + sequence + ","
                + TERRITORIES.get(index % TERRITORIES.size()) + ",Y,2026-01-01,";
    }

    private static TaxUnitCatalog catalogFromCsv(String csv) {
        try (MockedConstruction<ClassPathResource> ignored = Mockito.mockConstruction(ClassPathResource.class,
                (mock, context) -> Mockito.when(mock.getInputStream())
                    .thenReturn(new ByteArrayInputStream(csv.getBytes(StandardCharsets.UTF_8))))) {
            return new TaxUnitCatalog();
        }
    }
}
