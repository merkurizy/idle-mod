package dev.idlemod.offlineprogression;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Session counters. Reset when a server stops (not on start: spawn chunks deserialize and read
 * their persisted ledgers before SERVER_STARTED, so those read counters must survive the session).
 */
public final class Diagnostics {
	public final AtomicLong stampsRead = new AtomicLong();
	public final AtomicLong stampsWritten = new AtomicLong();
	public final AtomicLong stampsMissing = new AtomicLong();
	/** Chunks read with an unversioned (schema 1) ledger and adopted as-is. */
	public final AtomicLong ledgerLegacyReads = new AtomicLong();
	/** Chunks read with a malformed / unsupported ledger; baselined fail-closed. */
	public final AtomicLong ledgerCorruptReads = new AtomicLong();
	/** Chunks marked dirty by ChunkLedger.markDirtyLedgers before saves. */
	public final AtomicLong ledgerDirtyMarks = new AtomicLong();

	/** Sum of per-chunk stamp advances caused by live block entity ticks. */
	public final AtomicLong liveTicks = new AtomicLong();
	/** Ticks actually replayed by handlers. */
	public final AtomicLong paidTicks = new AtomicLong();
	/** Owed ticks skipped because every eligible block entity in the chunk was quiescent. */
	public final AtomicLong fastForwardedTicks = new AtomicLong();
	/** Debt dropped because a chunk had no eligible handler/epoch or an invalid ledger. */
	public final AtomicLong forfeitedTicks = new AtomicLong();
	public final AtomicLong unhandledChunks = new AtomicLong();
	/** Chunks rejected fail-closed because a component was unsupported/unreplayable. */
	public final AtomicLong rejectedChunks = new AtomicLong();
	public final AtomicLong handlerErrors = new AtomicLong();
	public final AtomicLong enqueuedChunks = new AtomicLong();

	public final AtomicLong drainCalls = new AtomicLong();
	public final AtomicLong drainNanosTotal = new AtomicLong();
	public final AtomicLong drainNanosWorst = new AtomicLong();

	public void recordDrain(long nanos) {
		drainCalls.incrementAndGet();
		drainNanosTotal.addAndGet(nanos);
		drainNanosWorst.accumulateAndGet(nanos, Math::max);
	}

	public void reset() {
		stampsRead.set(0);
		stampsWritten.set(0);
		stampsMissing.set(0);
		ledgerLegacyReads.set(0);
		ledgerCorruptReads.set(0);
		ledgerDirtyMarks.set(0);
		liveTicks.set(0);
		paidTicks.set(0);
		fastForwardedTicks.set(0);
		forfeitedTicks.set(0);
		unhandledChunks.set(0);
		rejectedChunks.set(0);
		handlerErrors.set(0);
		enqueuedChunks.set(0);
		drainCalls.set(0);
		drainNanosTotal.set(0);
		drainNanosWorst.set(0);
	}
}
