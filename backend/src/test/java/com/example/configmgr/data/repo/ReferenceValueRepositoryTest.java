package com.example.configmgr.data.repo;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith({MockitoExtension.class, OutputCaptureExtension.class})
class ReferenceValueRepositoryTest {

    @Mock
    private PrecheckReferenceValueRepository indexRepository;
    private ReferenceValueRepository repository;

    @BeforeEach
    void setUp() {
        this.repository = new ReferenceValueRepository(this.indexRepository);
    }

    @Test
    void queryFailureIsWarnedAndRethrownAsInfrastructureFailure(CapturedOutput output) {
        when(this.indexRepository.findExistingValues(anyLong(), anyString(), anyString(),
                anyCollection(), anyCollection()))
                .thenThrow(new DataAccessResourceFailureException("db unavailable"));

        assertThatThrownBy(() -> this.repository.findExisting(true, 11L, "DEF", "field", List.of("v")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("jobId=11")
                .hasCauseInstanceOf(DataAccessResourceFailureException.class);

        assertThat(output.getOut())
                .contains("Reference index query failed")
                .contains("jobId=11")
                .contains("refDef=DEF")
                .contains("field=field")
                .contains("db unavailable");
    }

    @Test
    void existingValuesReturnDistinctMatchesAndBlankCandidatesShortCircuit() {
        when(this.indexRepository.findExistingValues(eq(11L), eq("DEF"), eq("field"), anyCollection(),
                anyCollection())).thenReturn(List.of("A", "B"));

        assertThat(this.repository.findExisting(false, 11L, "DEF", "field",
                Arrays.asList("A", " ", null, "B")))
                .containsExactlyInAnyOrder("A", "B");
        assertThat(this.repository.findExisting(true, 11L, "DEF", "field", List.of("", "   "))).isEmpty();
        assertThat(this.repository.findExisting(true, null, "DEF", "field", List.of("A"))).isEmpty();
        verify(this.indexRepository, times(1)).findExistingValues(anyLong(), anyString(), anyString(),
                anyCollection(), anyCollection());
    }
}
