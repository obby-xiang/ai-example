package com.example.configmgr.seed;

import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.MapUtils;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
@Component
public class SeedStatus {

    public enum Seed {
        BASE("base");

        private final String key;

        Seed(String key) {
            this.key = key;
        }

        public String key() {
            return this.key;
        }
    }

    public enum State {
        PENDING, RUNNING, DONE, SKIPPED, FAILED
    }

    private final Map<Seed, State> states = new ConcurrentHashMap<>();

    private final Map<Seed, String> failures = new ConcurrentHashMap<>();

    public SeedStatus() {
        for (Seed seed : Seed.values()) {
            this.states.put(seed, State.PENDING);
        }
    }

    public synchronized void markRunning(Seed seed) {
        this.states.put(seed, State.RUNNING);
    }

    public synchronized void mark(Seed seed, State state, String detail) {
        this.states.put(seed, state);
        if (state == State.FAILED) {
            this.failures.put(seed, Objects.toString(detail, "unknown"));
            log.warn("Seed failed, readiness stays up and failure is exposed via /health/ready seed={} detail={}",
                    seed.key(), detail);
        } else {
            this.failures.remove(seed);
        }
    }

    public synchronized void markFailed(Seed seed, Throwable error) {
        if (error == null) {
            mark(seed, State.FAILED, "unknown");
            return;
        }
        String detail = "Seed operation failed (" + error.getClass().getSimpleName() + ")";
        this.states.put(seed, State.FAILED);
        this.failures.put(seed, detail);
        log.warn("Seed failed, readiness stays up and failure is exposed via /health/ready seed={} detail={}",
                seed.key(), detail, error);
    }

    public State stateOf(Seed seed) {
        return this.states.getOrDefault(seed, State.PENDING);
    }

    public boolean isReady() {
        State base = stateOf(Seed.BASE);
        return base == State.DONE || base == State.SKIPPED;
    }

    public Map<String, Object> describe() {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Seed seed : Seed.values()) {
            out.put(seed.key(), stateOf(seed).name());
        }
        Map<String, Object> failed = new LinkedHashMap<>();
        this.failures.forEach((seed, detail) -> failed.put(seed.key(), detail));
        if (MapUtils.isNotEmpty(failed)) {
            out.put("failures", failed);
        }
        return out;
    }
}
