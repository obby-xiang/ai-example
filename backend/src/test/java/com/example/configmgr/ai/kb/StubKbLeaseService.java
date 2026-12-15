package com.example.configmgr.ai.kb;

import com.example.configmgr.ai.config.AiProperties;
import com.example.configmgr.ai.run.LeaseService;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.mockito.Mockito.mock;

/**
 * 测试用 LeaseService：可控 leader 租约、verifyHeld 序列与 created 语义。
 */
final class StubKbLeaseService extends LeaseService {

    final AtomicInteger acquireCalls = new AtomicInteger();

    final AtomicInteger verifyCalls = new AtomicInteger();

    final AtomicInteger drivingStarts = new AtomicInteger();

    final AtomicInteger drivingStops = new AtomicInteger();

    final AtomicInteger releases = new AtomicInteger();

    final Deque<Hold> verifySequence = new ArrayDeque<>();

    final List<Lease> released = new ArrayList<>();

    volatile boolean available = true;

    volatile boolean created = true;

    volatile boolean held = true;

    private long epoch = 0L;

    private Lease current;

    StubKbLeaseService(String owner) {
        super(mock(StringRedisTemplate.class), new AiProperties(),
                (task, interval) -> () -> {
                }, owner);
    }

    @Override
    public synchronized AcquireResult acquireFenced(String key, String fenceKey, Duration ttl, String owner) {
        this.acquireCalls.incrementAndGet();
        if (!this.available) {
            return new AcquireResult(AcquireOutcome.UNAVAILABLE, null);
        }
        if (this.current != null && this.held) {
            return new AcquireResult(AcquireOutcome.ACQUIRED, this.current, false);
        }
        this.epoch++;
        this.current = new Lease(key, this.epoch, owner, this.created);
        return new AcquireResult(AcquireOutcome.ACQUIRED, this.current, this.created);
    }

    @Override
    public synchronized Hold verifyHeld(String key, long epoch, String owner) {
        this.verifyCalls.incrementAndGet();
        Hold next = this.verifySequence.pollFirst();
        if (next != null) {
            if (next == Hold.LOST) {
                this.held = false;
                this.current = null;
            }
            return next;
        }
        if (!this.held || this.current == null || this.current.epoch() != epoch) {
            this.held = false;
            return Hold.LOST;
        }
        return Hold.HELD;
    }

    @Override
    public synchronized void markDriving(Lease lease, java.util.function.BooleanSupplier alive,
                                         com.example.configmgr.ai.tenant.TenantUser identity, Duration renewTtl,
                                         Duration renewInterval) {
        this.drivingStarts.incrementAndGet();
    }

    @Override
    public synchronized void stopDriving(Lease lease) {
        this.drivingStops.incrementAndGet();
    }

    @Override
    public synchronized boolean release(Lease lease) {
        this.releases.incrementAndGet();
        this.released.add(lease);
        if (this.current != null && this.current.epoch() == lease.epoch() && this.current.key().equals(lease.key())) {
            this.held = false;
            this.current = null;
            return true;
        }
        return false;
    }

    synchronized boolean isHeldNow() {
        return this.held && this.current != null;
    }

    synchronized void setHeld(boolean held) {
        this.held = held;
        if (!held) {
            this.current = null;
        }
    }
}
