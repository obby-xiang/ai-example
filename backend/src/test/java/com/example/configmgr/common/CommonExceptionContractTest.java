package com.example.configmgr.common;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CommonExceptionContractTest {

    @Test
    void resourceNotFoundUsesDefaultCode() {
        ResourceNotFoundException exception = new ResourceNotFoundException("Task not found");

        assertThat(exception.getCode()).isEqualTo(ErrorCodes.RESOURCE_NOT_FOUND);
        assertThat(exception.getMessage()).isEqualTo("Task not found");
    }

    @Test
    void resourceNotFoundKeepsCustomCode() {
        ResourceNotFoundException exception =
                new ResourceNotFoundException(ErrorCodes.DEFINITION_DEPENDENCY_NOT_FOUND, "definition missing");

        assertThat(exception.getCode()).isEqualTo(ErrorCodes.DEFINITION_DEPENDENCY_NOT_FOUND);
        assertThat(exception.getMessage()).isEqualTo("definition missing");
    }

    @Test
    void resourceNotFoundFactoryBuildsBusinessMessage() {
        ResourceNotFoundException exception = ResourceNotFoundException.of("Task", 42L);

        assertThat(exception.getCode()).isEqualTo(ErrorCodes.RESOURCE_NOT_FOUND);
        assertThat(exception.getMessage()).isEqualTo("Task not found: 42");
    }

    @Test
    void conflictKeepsCodeAndMessage() {
        ConflictException exception = new ConflictException(ErrorCodes.TASK_FINALIZED, "task is final");

        assertThat(exception.getCode()).isEqualTo(ErrorCodes.TASK_FINALIZED);
        assertThat(exception.getMessage()).isEqualTo("task is final");
    }

    @Test
    void conflictRejectsNullCode() {
        assertThatThrownBy(() -> new ConflictException(null, "task is final"))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void conflictRejectsNullMessage() {
        assertThatThrownBy(() -> new ConflictException(ErrorCodes.TASK_FINALIZED, null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void resourceNotFoundRejectsNullCode() {
        assertThatThrownBy(() -> new ResourceNotFoundException(null, "task missing"))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void resourceNotFoundRejectsNullMessage() {
        assertThatThrownBy(() -> new ResourceNotFoundException((String) null))
                .isInstanceOf(NullPointerException.class);
        assertThatThrownBy(() -> new ResourceNotFoundException(ErrorCodes.RESOURCE_NOT_FOUND, null))
                .isInstanceOf(NullPointerException.class);
    }

    @Test
    void codedIllegalArgumentKeepsItsIsARelationship() {
        CodedIllegalArgumentException exception =
                new CodedIllegalArgumentException(ErrorCodes.BAD_REQUEST, "bad argument");

        assertThat(exception).isInstanceOf(IllegalArgumentException.class);
        assertThat(exception).isInstanceOf(CodedException.class);
        assertThat(exception.getCode()).isEqualTo(ErrorCodes.BAD_REQUEST);
    }

    @Test
    void codedIllegalStateKeepsItsIsARelationship() {
        CodedIllegalStateException exception =
                new CodedIllegalStateException(ErrorCodes.ILLEGAL_STATE, "bad state");

        assertThat(exception).isInstanceOf(IllegalStateException.class);
        assertThat(exception).isInstanceOf(CodedException.class);
        assertThat(exception.getCode()).isEqualTo(ErrorCodes.ILLEGAL_STATE);
    }

    @Test
    void aiStateUnavailableUsesRedisUnavailableCode() {
        AiStateUnavailableException exception = new AiStateUnavailableException("redis unavailable");

        assertThat(exception).isInstanceOf(CodedIllegalStateException.class);
        assertThat(exception.getCode()).isEqualTo(ErrorCodes.AI_REDIS_UNAVAILABLE);
        assertThat(exception.getMessage()).isEqualTo("redis unavailable");
    }
}
