package com.example.configmgr.perf.production;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicLong;

import com.example.configmgr.perf.redis.CountingRedis;
import io.lettuce.core.protocol.CommandArgs;
import io.lettuce.core.protocol.RedisCommand;

/** Real command counters shared by the production harness; timing and failure attribution live in CommandObservation. */
class ProductionCommandMetrics {

	protected final AtomicLong commands = new AtomicLong();

	protected final AtomicLong scanPages = new AtomicLong();

	protected final AtomicLong keyspaceScanPages = new AtomicLong();

	protected final AtomicLong hashScanPages = new AtomicLong();

	protected final AtomicLong requestBytes = new AtomicLong();

	protected final AtomicLong failedCommands = new AtomicLong();

	protected void onCommandStarted(RedisCommand<?, ?, ?> command) {
		this.commands.incrementAndGet();
		String type = String.valueOf(command.getType());
		if ("SCAN".equals(type) || "HSCAN".equals(type) || "SSCAN".equals(type) || "ZSCAN".equals(type)) {
			this.scanPages.incrementAndGet();
		}
		if ("SCAN".equals(type)) {
			this.keyspaceScanPages.incrementAndGet();
		}
		if ("HSCAN".equals(type)) {
			this.hashScanPages.incrementAndGet();
		}
		CommandArgs<?, ?> args = command.getArgs();
		if (args != null) {
			this.requestBytes.addAndGet(args.toCommandString().getBytes(StandardCharsets.UTF_8).length);
		}
	}

	protected void onCommandFailed() {
		this.failedCommands.incrementAndGet();
	}

	CountingRedis.Snapshot snapshot() {
		return new CountingRedis.Snapshot(this.commands.get(), 0L, this.scanPages.get(), 0L,
				this.requestBytes.get(), 0L);
	}

	long failedCommands() {
		return this.failedCommands.get();
	}

	long keyspaceScanPages() {
		return this.keyspaceScanPages.get();
	}

	long hashScanPages() {
		return this.hashScanPages.get();
	}

}
