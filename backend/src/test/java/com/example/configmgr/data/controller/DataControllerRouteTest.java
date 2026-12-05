package com.example.configmgr.data.controller;

import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.GetMapping;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S31：/api/data/{defCode}/count 端点已删除，数据浏览只使用分页端点。
 */
class DataControllerRouteTest {

    @Test
    void countEndpointIsNotMapped() {
        Set<String> paths = Arrays.stream(DataController.class.getDeclaredMethods())
                .flatMap(method -> Arrays.stream(method.getAnnotationsByType(GetMapping.class)))
                .flatMap(mapping -> Arrays.stream(mapping.value()))
                .collect(Collectors.toSet());

        assertThat(paths).doesNotContain("/{defCode}/count");
        assertThat(paths).contains("/{defCode}");
    }
}
