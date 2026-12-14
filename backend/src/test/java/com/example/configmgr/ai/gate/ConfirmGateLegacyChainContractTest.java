package com.example.configmgr.ai.gate;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * B3d 轨道 D：ConfirmGate 旧 latch/阻塞等待与旧 submitDecision 链的静态删除契约。
 *
 * <p>本测试只读生产源码，不启动 Spring、不连 Redis；它锁的是“定稿已删除旧链”这一结构事实。
 */
class ConfirmGateLegacyChainContractTest {

    private static final Path CONFIRM_GATE = Path.of(
            "src/main/java/com/example/configmgr/ai/gate/ConfirmGate.java");

    private static final Path MAIN_JAVA = Path.of("src/main/java");

    @Test
    void latchAndBlockingAwaitAreRemoved() throws IOException {
        String source = Files.readString(CONFIRM_GATE, StandardCharsets.UTF_8);

        assertThat(source).doesNotContain("CountDownLatch");
        assertThat(source).doesNotContain("Map<String, Latch> latches");
        assertThat(source).doesNotContain("latch.await(");
        assertThat(source).doesNotContain("waitForDecision(");
        assertThat(source).doesNotContain("waitLoop(");
        assertThat(source).contains("throw new RunParkedException");
    }

    @Test
    void legacySubmitDecisionHasNoDefinitionOrProductionCaller() throws IOException {
        String source = Files.readString(CONFIRM_GATE, StandardCharsets.UTF_8);

        assertThat(source).doesNotContain("Submission submitDecision(");
        assertThat(source).doesNotContain("public Submission submitDecision");

        try (Stream<Path> files = Files.walk(MAIN_JAVA)) {
            List<String> callers = files
                    .filter(path -> path.toString().endsWith(".java"))
                    .filter(path -> !path.equals(CONFIRM_GATE))
                    .filter(path -> {
                        try {
                            return Files.readString(path, StandardCharsets.UTF_8).contains(".submitDecision(");
                        } catch (IOException ex) {
                            throw new IllegalStateException("read failed: " + path, ex);
                        }
                    })
                    .map(Path::toString)
                    .toList();
            assertThat(callers).as("生产代码不得再调用旧 submitDecision").isEmpty();
        }
    }
}
