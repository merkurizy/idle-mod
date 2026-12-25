package dev.idlemod.offlineprogression;

import dev.idlemod.offlineprogression.handler.ReplayHandler;
import dev.idlemod.offlineprogression.mixin.HopperBlockEntityAccessor;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.HopperBlockEntity;
import net.minecraft.registry.Registries;
import net.minecraft.registry.RegistryKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.ChunkStatus;
import net.minecraft.world.chunk.WorldChunk;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Queue, readiness gate, budgeted drain loop, epoch filtering and handler dispatch.
 *
 * Invariants:
 * - Never loads a chunk: only non-loading getChunk(..., FULL, false) lookups.
 * - Only replays chunks that are loaded and block-ticking (shouldTickBlocksInChunk)
 *   with all 8 neighbours loaded at FULL.
 * - Payable downtime is {@code owed = clock.offset() - entry.offsetSeen()}; online time
 *   (even while unloaded) never increases offset, so it is never paid.
 * - Each replayed tick pays one owed tick: stamp += done, offsetSeen += done. When the chunk
 *   has no owed ticks left it settles to stamp = now, offsetSeen = offset.
 * - Only block entities whose position AND block entity type are inside the chunk's epoch are
 *   replayed (fail closed if the epoch is null/empty), so machines placed after downtime accrued
 *   or a machine replaced by a different type at the same position do not inherit it. The epoch
 *   is persisted in chunk NBT and kept frozen while the chunk still has unpaid owed ticks, across
 *   unload/reload and server restarts.
 * - All active (eligible, non-quiescent) block entities of a chunk are stepped in lockstep: one
 *   engine step pre-checks every active BE (canTick) and then applies one tick to each (tickOnce).
 *   The ledger records exactly the number of steps applied to every active BE, so no BE can be
 *   partially advanced or over-paid relative to the others.
 * - Quiescent block entities are not ticked and do not limit chunk advancement; if all eligible
 *   block entities in the chunk are quiescent the remaining owed ticks are fast-forwarded without
 *   replay. A failing tick is counted as consumed for the whole chunk and stops further replay.
 * - Forfeits remaining owed ticks once for chunks with no eligible block entity (no queue spin).
 *
 * Scheduling:
 * - {@code queue} holds entries ready to be looked at.
 * - {@code deferred} holds entries whose chunk was not ready / still in backoff (retryAt).
 *   Keeping them out of the active queue means a large number of unready chunks (e.g. the
 *   non-block-ticking border ring around the loaded area) can never starve ready chunks.
 *   Deferred entries are promoted back when {@code world.getTime() >= retryAt}.
 */
public final class CatchupService {
	/**
	 * Max ticks replayed on one chunk in a single visit. Kept small so the wall-clock deadline is
	 * checked often: a JIT-cold furnace tick can cost ~10 us, so 512 ticks in one burst would blow
	 * past the 2 ms per-tick deadline.
	 */
	public static final long MAX_TICKS_PER_CHUNK_TICK = 128L;
	public static final long MAX_TICKS_PER_WORLD_TICK = 4096L;
	public static final long DEFAULT_DEADLINE_NANOS = 2_000_000L; // 2 ms per world tick
	public static final long RETRY_DELAY_TICKS = 20L;
	/** Max chunks actually worked on (paid, fast-forwarded or forfeited) per drain call. */
	public static final int MAX_PRODUCTIVE_POLLS = 64;

	private enum OutcomeKind { NONE, QUIESCENT, ACTIVE, FORFEITED, REJECTED }

	private record Outcome(OutcomeKind kind, long done, String reason, List<ChunkPos> participants) {
		static Outcome none() {
			return new Outcome(OutcomeKind.NONE, 0L, null, List.of());
		}

		static Outcome quiescent(List<ChunkPos> participants) {
			return new Outcome(OutcomeKind.QUIESCENT, 0L, null, participants);
		}

		static Outcome active(long done, List<ChunkPos> participants) {
			return new Outcome(OutcomeKind.ACTIVE, done, null, participants);
		}

		static Outcome forfeited(List<ChunkPos> participants) {
			return new Outcome(OutcomeKind.FORFEITED, 0L, null, participants);
		}

		static Outcome rejected(String reason, List<ChunkPos> participants) {
			return new Outcome(OutcomeKind.REJECTED, 0L, reason, participants);
		}
	}

	private final List<ReplayHandler> handlers = new CopyOnWriteArrayList<>();
	private final Map<RegistryKey<World>, QueueState> queues = new ConcurrentHashMap<>();

	private static final class QueueState {
		final ArrayDeque<ChunkLedger.Entry> queue = new ArrayDeque<>();
		final ArrayList<ChunkLedger.Entry> deferred = new ArrayList<>();
	}

	public void registerHandler(ReplayHandler handler) {
		handlers.add(handler);
	}

	public void clear() {
		queues.clear();
	}

	private QueueState queueFor(RegistryKey<World> key) {
		return queues.computeIfAbsent(key, k -> new QueueState());
	}

	/** Enqueues a chunk if it is not already queued (active queue or deferred list). */
	public void enqueue(ServerWorld world, ChunkPos pos) {
		ChunkLedger.Entry e = OfflineProgression.LEDGER.getOrCreate(world, pos);
		QueueState qs = queueFor(world.getRegistryKey());
		synchronized (qs) {
			enqueueLocked(qs, e);
		}
	}

	private void enqueueLocked(QueueState qs, ChunkLedger.Entry e) {
		if (e.queued) {
			return;
		}
		e.queued = true;
		qs.queue.addLast(e);
		OfflineProgression.DIAG.enqueuedChunks.incrementAndGet();
	}

	/**
	 * Enqueues every loaded chunk of the world, clears retry backoff and promotes deferred entries
	 * back into the active queue (used by the /offline commands after the clock moves or to force a
	 * pass). Deferred entries whose chunk has unloaded are dropped.
	 */
	public void enqueueLoaded(ServerWorld world) {
		ChunkLedger.WorldLedger wl = OfflineProgression.LEDGER.worldLedger(world.getRegistryKey());
		if (wl == null) {
			return;
		}
		QueueState qs = queueFor(world.getRegistryKey());
		synchronized (qs) {
			Iterator<ChunkLedger.Entry> it = qs.deferred.iterator();
			while (it.hasNext()) {
				ChunkLedger.Entry e = it.next();
				it.remove();
				if (!wl.active.contains(e.pos)) {
					e.queued = false;
					continue;
				}
				e.retryAt = 0L;
				qs.queue.addLast(e);
			}
			for (Long pos : wl.active) {
				ChunkLedger.Entry e = wl.entries.get(pos);
				if (e == null) {
					continue;
				}
				e.retryAt = 0L;
				enqueueLocked(qs, e);
			}
		}
	}

	public int queuedCount(RegistryKey<World> key) {
		QueueState qs = queues.get(key);
		if (qs == null) {
			return 0;
		}
		synchronized (qs) {
			return qs.queue.size() + qs.deferred.size();
		}
	}

	/** Per-world tick entry point (Fabric END_WORLD_TICK). */
	public void drain(ServerWorld world) {
		drain(world, MAX_TICKS_PER_WORLD_TICK, DEFAULT_DEADLINE_NANOS);
	}

	/**
	 * Processes queued chunks for one world.
	 *
	 * @param tickBudget    max replayed ticks this call
	 * @param deadlineNanos max wall time this call (e.g. 2_000_000 = 2 ms)
	 * @return total ticks replayed
	 */
	public long drain(ServerWorld world, long tickBudget, long deadlineNanos) {
		long start = System.nanoTime();
		QueueState qs = queues.get(world.getRegistryKey());
		if (qs == null || !OfflineProgression.CLOCK.isReady()) {
			return 0L;
		}
		ChunkLedger.WorldLedger wl = OfflineProgression.LEDGER.worldLedger(world.getRegistryKey());
		if (wl == null) {
			return 0L;
		}
		OfflineProgression.JOURNAL.ensureLoaded(world);
		if (!OfflineProgression.JOURNAL.isHealthy()) {
			// Fail closed: pending journal state cannot be reconciled safely, so do not tick,
			// forfeit, settle or dirty any chunk while the journal is unhealthy.
			return 0L;
		}

		long deadline = start + deadlineNanos;
		long budget = tickBudget;
		long now = OfflineProgression.CLOCK.now();
		long offset = OfflineProgression.CLOCK.offset();
		long enabledSince = OfflineProgression.CLOCK.enabledSince();
		long gameTime = world.getTime();
		long doneTotal = 0L;
		int productive = 0;

		try {
			// Promote deferred entries whose backoff elapsed; drop entries whose chunk unloaded.
			synchronized (qs) {
				if (!qs.deferred.isEmpty()) {
					Iterator<ChunkLedger.Entry> it = qs.deferred.iterator();
					while (it.hasNext()) {
						ChunkLedger.Entry e = it.next();
						if (!wl.active.contains(e.pos)) {
							e.queued = false;
							it.remove();
						} else if (gameTime >= e.retryAt) {
							e.retryAt = 0L;
							it.remove();
							qs.queue.addLast(e);
						}
					}
				}
			}

			while (budget > 0L && productive < MAX_PRODUCTIVE_POLLS && System.nanoTime() < deadline) {
				ChunkLedger.Entry e;
				synchronized (qs) {
					e = qs.queue.pollFirst();
				}
				if (e == null) {
					break;
				}

				// Chunk unloaded: drop from queue; CHUNK_LOAD will re-enqueue it and NBT holds the ledger.
				if (!wl.active.contains(e.pos)) {
					e.queued = false;
					continue;
				}

				long stamp = e.stamp();
				long seen = e.offsetSeen();
				if (stamp <= 0L || stamp < enabledSince || stamp > now || seen < 0L || seen > offset) {
					// Pre-install, unstamped, old chunk without offsetSeen, or clock reset: baseline
					// at now with nothing owed, forfeiting any implied debt. No save is needed: if
					// the chunk is not saved it baselines again next time (still fail-closed).
					e.setStamp(now);
					e.setOffsetSeen(offset);
					e.queued = false;
					continue;
				}

				long owed = offset - seen;
				if (owed <= 0L) {
					// Nothing payable. Settle the accounted stamp to now, which absorbs online time
					// spent unloaded / non-block-ticking without paying anything. Stamp-only change:
					// the persisted offsetSeen is unchanged, so no chunk save is needed.
					if (stamp != now) {
						e.setStamp(now);
					}
					e.queued = false;
					continue;
				}

				if (gameTime < e.retryAt) {
					synchronized (qs) {
						qs.deferred.add(e);
					}
					continue;
				}

				if (!isReady(world, e.chunkPos)) {
					// Not ready: park in the deferred list so other chunks are not blocked behind it.
					e.retryAt = gameTime + RETRY_DELAY_TICKS;
					synchronized (qs) {
						qs.deferred.add(e);
					}
					continue;
				}

				productive++;
				long max = Math.min(Math.min(owed, MAX_TICKS_PER_CHUNK_TICK), budget);
				ProgressReporter.ChunkRecord rec = OfflineProgression.REPORT.newChunkRecord(e.chunkPos, owed);
				long chunkStart = System.nanoTime();
				Outcome outcome;
				try {
					outcome = replayChunk(world, e, max, rec);
				} catch (Journal.CrashSimulationException crash) {
					throw crash;
				} catch (Throwable t) {
					OfflineProgression.LOGGER.error("Catch-up failed for chunk {} in {}",
							e.chunkPos, world.getRegistryKey(), t);
					OfflineProgression.DIAG.handlerErrors.incrementAndGet();
					rec.reason = t.getClass().getSimpleName();
					if (!OfflineProgression.JOURNAL.isHealthy()) {
						// A durable journal operation failed: fail closed without settling, forfeiting
						// or mutating any ledger. The chunk stays queued for a later safe session.
						rec.finish(System.nanoTime() - chunkStart);
						rec.outcome = "error";
						OfflineProgression.REPORT.recordChunk(rec);
						synchronized (qs) {
							qs.queue.addFirst(e);
						}
						break;
					}
					outcome = Outcome.none();
				}
				rec.finish(System.nanoTime() - chunkStart);

				if (outcome.kind() == OutcomeKind.REJECTED) {
					// Unsupported/unreplayable component(s): fail closed every participating chunk
					// before any member was ticked, forfeit the remaining debt once and persist the
					// settlement so it is never retried or double counted.
					settleParticipants(world, outcome, qs, e, now, offset, true);
					OfflineProgression.DIAG.unhandledChunks.incrementAndGet();
					OfflineProgression.DIAG.rejectedChunks.incrementAndGet();
					OfflineProgression.DIAG.forfeitedTicks.addAndGet(owed);
					OfflineProgression.LOGGER.debug("Rejected offline replay for chunk {} in {}: {}",
							e.chunkPos, world.getRegistryKey(), outcome.reason());
					rec.outcome = "rejected";
					rec.reason = outcome.reason();
					rec.forfeited = owed;
					OfflineProgression.REPORT.recordChunk(rec);
					continue;
				}

				if (outcome.kind() == OutcomeKind.NONE) {
					// No eligible block entity in this chunk's epoch: forfeit remaining owed debt once.
					// Mark dirty so the forfeited ledger is persisted even if the chunk unloads before
					// the next save; otherwise the same debt would be forfeited again after restart.
					settle(e, now, offset);
					e.queued = false;
					OfflineProgression.LEDGER.markLedgerDirty(world, e);
					markDirty(world, e.chunkPos);
					OfflineProgression.DIAG.unhandledChunks.incrementAndGet();
					OfflineProgression.DIAG.forfeitedTicks.addAndGet(owed);
					rec.outcome = rec.reason != null ? "error" : "forfeited";
					rec.forfeited = owed;
					OfflineProgression.REPORT.recordChunk(rec);
					continue;
				}

				if (outcome.kind() == OutcomeKind.QUIESCENT) {
					// Every eligible block entity is in a state where the vanilla tick is a no-op
					// forever (absent external changes): fast-forward the remaining owed downtime.
					// replayChunk already journaled and applied the settlement of every participating
					// chunk ledger, so only queue bookkeeping remains.
					settleParticipants(world, outcome, qs, e, now, offset, false);
					OfflineProgression.DIAG.fastForwardedTicks.addAndGet(owed);
					rec.outcome = "quiescent";
					rec.fastForwarded = owed;
					OfflineProgression.REPORT.recordChunk(rec);
					continue;
				}

				if (outcome.kind() == OutcomeKind.FORFEITED) {
					// An eligible handler could not advance at all: replayChunk journaled and applied
					// the settlement of every participating chunk ledger (state unchanged).
					settleParticipants(world, outcome, qs, e, now, offset, false);
					OfflineProgression.DIAG.unhandledChunks.incrementAndGet();
					OfflineProgression.DIAG.forfeitedTicks.addAndGet(owed);
					rec.outcome = rec.reason != null ? "error" : "forfeited";
					rec.forfeited = owed;
					OfflineProgression.REPORT.recordChunk(rec);
					continue;
				}

				long done = Math.min(outcome.done(), max);
				if (done <= 0L) {
					settleParticipants(world, outcome, qs, e, now, offset, false);
					OfflineProgression.DIAG.unhandledChunks.incrementAndGet();
					OfflineProgression.DIAG.forfeitedTicks.addAndGet(owed);
					rec.outcome = rec.reason != null ? "error" : "forfeited";
					rec.forfeited = owed;
					OfflineProgression.REPORT.recordChunk(rec);
					continue;
				}

				// replayChunk already advanced every participating chunk ledger (including this
				// chunk's entry) atomically with the journal COMPLETE record, so do not add the
				// paid ticks again here.
				budget -= done;
				doneTotal += done;
				OfflineProgression.DIAG.paidTicks.addAndGet(done);

				boolean settled = e.offsetSeen() >= offset;
				if (settled) {
					settle(e, now, offset);
				}
				// Critical: persist the paid ledger, otherwise the same debt would be paid again after reload.
				OfflineProgression.LEDGER.markLedgerDirty(world, e);
				markDirty(world, e.chunkPos);
				for (ChunkPos cp : outcome.participants()) {
					if (cp.equals(e.chunkPos)) {
						continue;
					}
					ChunkLedger.Entry pe = OfflineProgression.LEDGER.get(world.getRegistryKey(), cp);
					if (pe == null) {
						continue;
					}
					if (pe.offsetSeen() >= offset) {
						if (pe.stamp() != now) {
							settle(pe, now, offset);
						}
						OfflineProgression.LEDGER.markLedgerDirty(world, pe);
						markDirty(world, cp);
						removeQueued(qs, pe);
					} else {
						// A non-start participant still owes ticks (e.g. only one chunk was queued):
						// ensure it stays in the queue so its remaining debt is accounted for.
						synchronized (qs) {
							if (!pe.queued) {
								enqueueLocked(qs, pe);
							}
						}
					}
				}

				rec.outcome = "paid";
				rec.paid = done;
				OfflineProgression.REPORT.recordChunk(rec);

				if (!settled) {
					// Still owes ticks and is ready: put it back at the tail so the rest of this drain's
					// budget/deadline can be spent on it (subject to MAX_PRODUCTIVE_POLLS).
					synchronized (qs) {
						qs.queue.addLast(e);
					}
				} else {
					e.queued = false;
				}
			}

			// Flush/aggregate the developer report when the run is idle or has stalled. Checking all
			// worlds avoids cutting an episode short while another world still has queued chunks.
			MinecraftServer server = world.getServer();
			boolean allIdle = true;
			if (server != null) {
				for (ServerWorld w : server.getWorlds()) {
					if (queuedCount(w.getRegistryKey()) > 0) {
						allIdle = false;
						break;
					}
				}
			}
			OfflineProgression.REPORT.onDrainEnd(server, productive > 0, allIdle, world.getTime());
		} finally {
			OfflineProgression.DIAG.recordDrain(System.nanoTime() - start);
		}
		return doneTotal;
	}

	private static void settle(ChunkLedger.Entry e, long now, long offset) {
		e.setStamp(now);
		e.setOffsetSeen(offset);
	}

	/**
	 * Settles every participating chunk of a failed/quiescent cluster. The start chunk is the one
	 * whose record is being reported; all other participants are dropped from the queue because
	 * their ledger no longer owes anything. For a rejected/forfeited cluster the settlement values
	 * are written and marked dirty here; for a quiescent cluster replayChunk already persisted them.
	 */
	private static void settleParticipants(ServerWorld world, Outcome outcome, QueueState qs,
			ChunkLedger.Entry current, long now, long offset, boolean markDirtyAll) {
		LinkedHashSet<ChunkPos> all = new LinkedHashSet<>(outcome.participants());
		all.add(current.chunkPos);
		for (ChunkPos cp : all) {
			ChunkLedger.Entry pe = cp.equals(current.chunkPos) ? current
					: OfflineProgression.LEDGER.get(world.getRegistryKey(), cp);
			if (pe == null) {
				continue;
			}
			if (markDirtyAll) {
				settle(pe, now, offset);
				OfflineProgression.LEDGER.markLedgerDirty(world, pe);
				markDirty(world, cp);
			}
			if (pe != current) {
				removeQueued(qs, pe);
			}
		}
		current.queued = false;
	}

	private static void removeQueued(QueueState qs, ChunkLedger.Entry pe) {
		synchronized (qs) {
			Iterator<ChunkLedger.Entry> it = qs.queue.iterator();
			while (it.hasNext()) {
				if (it.next() == pe) {
					it.remove();
				}
			}
			qs.deferred.removeIf(x -> x == pe);
			pe.queued = false;
		}
	}

	/** Marks a loaded chunk dirty so its current ledger values are serialized by the next save. */
	private static void markDirty(ServerWorld world, ChunkPos pos) {
		Chunk chunk = world.getChunk(pos.x, pos.z, ChunkStatus.FULL, false);
		if (chunk != null) {
			chunk.setNeedsSaving(true);
		}
	}

	/**
	 * Readiness gate: chunk is block-ticking in this world AND the 3x3 chunk neighbourhood is loaded
	 * at FULL (so block state changes / neighbour updates cannot touch an unloaded chunk).
	 */
	public boolean isReady(ServerWorld world, ChunkPos pos) {
		if (!world.shouldTickBlocksInChunk(pos.toLong())) {
			return false;
		}
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				if (world.getChunk(pos.x + dx, pos.z + dz, ChunkStatus.FULL, false) == null) {
					return false;
				}
			}
		}
		return true;
	}

	// ------------------------------------------------------------------ epochs

	/**
	 * Captures the supported-BE epoch of a freshly loaded chunk (Fabric CHUNK_LOAD).
	 *
	 * <p>If the entry already has an epoch and catch-up is pending (positive unpaid owed), the
	 * persisted/frozen epoch is kept instead of re-snapshotting the live chunk, so block entities
	 * placed or replaced while debt was pending cannot become eligible on reload. When the clock is
	 * not ready yet (spawn chunks may load before SERVER_STARTED), an existing epoch is kept and
	 * the decision is made later by {@link #refreshEpochs} once the clock is loaded.
	 */
	public void captureEpoch(ServerWorld world, WorldChunk chunk) {
		ChunkLedger.Entry e = OfflineProgression.LEDGER.getOrCreate(world, chunk.getPos());
		if (e.epoch() != null) {
			if (!OfflineProgression.CLOCK.isReady()) {
				return;
			}
			long seen = e.offsetSeen();
			long offset = OfflineProgression.CLOCK.offset();
			if (seen >= 0L && seen < offset) {
				// Unpaid downtime is still pending: keep the frozen epoch.
				return;
			}
		}
		ChunkLedger.EpochEntry[] fresh = snapshotEpoch(world, chunk);
		updateEpoch(world, chunk, e, fresh);
	}

	/**
	 * Applies a new epoch snapshot. Only changes that affect persisted state are written:
	 * a null/empty epoch becoming empty is kept in memory without dirtying the chunk, because
	 * empty epochs are not persisted (the chunk NBT key is removed instead). Completeness is part
	 * of the comparison: a legacy incomplete epoch that becomes a fresh complete snapshot with the
	 * same entries must be rewritten (schema-3 version key) on the next save.
	 */
	private void updateEpoch(ServerWorld world, WorldChunk chunk, ChunkLedger.Entry e,
			ChunkLedger.EpochEntry[] fresh) {
		ChunkLedger.EpochEntry[] old = e.epoch();
		boolean oldComplete = e.epochComplete();
		if (oldComplete && Arrays.equals(old, fresh)) {
			return;
		}
		e.setEpoch(fresh);
		e.setEpochComplete(true);
		// Only dirty the chunk when the persisted epoch list actually changes (non-empty old
		// or new). A fresh/legacy empty epoch becoming a complete empty epoch only affects the
		// schema version key written on the next ordinary chunk save and must not break the
		// dirty-only save invariant for the many empty chunks.
		boolean persisted = (old != null && old.length > 0) || fresh.length > 0;
		if (persisted) {
			// Persist the refreshed/removed epoch (and schema-3 completeness) with the chunk
			// even if nothing else dirties it.
			OfflineProgression.LEDGER.markLedgerDirty(world, e);
			chunk.setNeedsSaving(true);
		}
	}

	/**
	 * Re-snapshots the block-entity epoch of active chunks that have no unaccounted downtime.
	 * Called on server start (after the clock is loaded), before saves/stops and by
	 * /offline simulate before synthetic downtime is added: block entities placed during the
	 * current session become eligible for future downtime, while chunks with debt still pending
	 * keep their frozen epoch so newly placed block entities cannot inherit older debt. Refreshing
	 * marks the chunk dirty only when the persisted epoch actually changed.
	 */
	public void refreshEpochs(ServerWorld world) {
		ChunkLedger.WorldLedger wl = OfflineProgression.LEDGER.worldLedger(world.getRegistryKey());
		if (wl == null || !OfflineProgression.CLOCK.isReady()) {
			return;
		}
		long offset = OfflineProgression.CLOCK.offset();
		for (Long pos : wl.active) {
			ChunkLedger.Entry e = wl.entries.get(pos);
			if (e == null) {
				continue;
			}
			long seen = e.offsetSeen();
			if (seen >= 0L && seen < offset) {
				// Unpaid downtime is still pending for this chunk: keep the epoch frozen.
				continue;
			}
			Chunk chunk = world.getChunk(ChunkPos.getPackedX(pos), ChunkPos.getPackedZ(pos),
					ChunkStatus.FULL, false);
			if (chunk instanceof WorldChunk worldChunk) {
				ChunkLedger.EpochEntry[] fresh = snapshotEpoch(world, worldChunk);
				updateEpoch(world, worldChunk, e, fresh);
			}
		}
	}

	private ChunkLedger.EpochEntry[] snapshotEpoch(ServerWorld world, WorldChunk chunk) {
		List<ChunkLedger.EpochEntry> entries = new ArrayList<>();
		for (BlockEntity be : chunk.getBlockEntities().values()) {
			if (be == null || be.isRemoved()) {
				continue;
			}
			BlockState state = chunk.getBlockState(be.getPos());
			if (!isSupported(be) && !ChunkLedger.isSupportedPassive(be, state)
					&& !ChunkLedger.hasTicker(world, state, be)) {
				continue;
			}
			Identifier typeId = Registries.BLOCK_ENTITY_TYPE.getId(be.getType());
			if (typeId == null) {
				continue;
			}
			entries.add(new ChunkLedger.EpochEntry(be.getPos().asLong(), typeId));
		}
		ChunkLedger.EpochEntry[] sorted = entries.toArray(new ChunkLedger.EpochEntry[0]);
		Arrays.sort(sorted);
		return sorted;
	}

	/** True only if the block entity's position and type both match the chunk's epoch. */
	private boolean isSupported(BlockEntity be) {
		for (ReplayHandler handler : handlers) {
			if (handler.supports(be)) {
				return true;
			}
		}
		return false;
	}

	private record Active(ComponentPlanner.Node node) {
		ReplayHandler handler() {
			return node.handler;
		}

		BlockEntity be() {
			return node.be;
		}
	}

	/**
	 * Replays up to maxTicks ticks of the chunk's validated connected components.
	 *
	 * <p>The planner validates every component that contains an epoch-eligible tickable member and
	 * either returns a non-quiescent plan, reports that all components are quiescent, or rejects the
	 * whole chunk before anything is ticked. Quiescent components are skipped (their future vanilla
	 * ticks are no-ops); active components' tickables are stepped in vanilla global block entity
	 * ticker order and in lockstep (pre-check every active member with canTick, then apply one
	 * tickOnce to each). Virtual time is supplied through {@link ReplayContext} so hopper
	 * lastTickTime ordering matches vanilla; participating hoppers are normalized back to the live
	 * world time before and after the batch.
	 */
	private Outcome replayChunk(ServerWorld world, ChunkLedger.Entry e, long maxTicks,
			ProgressReporter.ChunkRecord rec) throws java.io.IOException {
		OfflineProgression.JOURNAL.ensureLoaded(world);
		if (!OfflineProgression.JOURNAL.isHealthy()) {
			throw new java.io.IOException("journal unhealthy: " + OfflineProgression.JOURNAL.unhealthyReason());
		}
		ChunkLedger.EpochEntry[] epoch = e.epoch();
		if (epoch == null || epoch.length == 0) {
			return Outcome.none();
		}
		Chunk chunk = world.getChunk(e.chunkPos.x, e.chunkPos.z, ChunkStatus.FULL, false);
		if (!(chunk instanceof WorldChunk worldChunk)) {
			return Outcome.none();
		}
		ComponentPlanner planner = new ComponentPlanner(world, worldChunk, handlers, rec);
		ComponentPlanner.Plan plan = planner.plan();
		if (plan.rejected()) {
			return Outcome.rejected(plan.reason(), new ArrayList<>(plan.chunks()));
		}
		if (plan.components().isEmpty()) {
			return Outcome.none();
		}

		List<Active> active = new ArrayList<>();
		List<HopperBlockEntity> participatingHoppers = new ArrayList<>();
		Map<ChunkPos, Set<BlockPos>> nodesByChunk = new LinkedHashMap<>();
		for (ComponentPlanner.Component component : plan.components()) {
			for (ComponentPlanner.Node node : component.members) {
				ChunkPos cp = new ChunkPos(node.pos.getX() >> 4, node.pos.getZ() >> 4);
				nodesByChunk.computeIfAbsent(cp, k -> new LinkedHashSet<>()).add(node.pos);
			}
			for (ComponentPlanner.Node node : component.tickables) {
				if (node.isHopper()) {
					participatingHoppers.add((HopperBlockEntity) node.be);
				}
			}
			if (component.quiescent) {
				for (ComponentPlanner.Node node : component.tickables) {
					rec.addBe(node.pos, typeId(node.be), node.handler != null ? node.handler.id() : null,
							"skipped", 0L, "quiescent");
				}
				continue;
			}
			for (ComponentPlanner.Node node : component.tickables) {
				active.add(new Active(node));
			}
		}
		List<ChunkPos> participants = new ArrayList<>(nodesByChunk.keySet());
		if (participants.isEmpty() || !nodesByChunk.containsKey(e.chunkPos)) {
			return Outcome.rejected("plan does not include start chunk " + e.chunkPos, participants);
		}
		long liveTime = world.getTime();
		// Vanilla hoppers write world time into lastTickTime every tick; whether the component is
		// replayed or fast-forwarded as quiescent, normalize participating hoppers to the live
		// timeline so later live ticks compare against the same timestamps vanilla would have.
		setLastTickTime(participatingHoppers, liveTime);
		long now = OfflineProgression.CLOCK.now();
		long offset = OfflineProgression.CLOCK.offset();
		long enabledSince = OfflineProgression.CLOCK.enabledSince();
		long allowed = maxTicks;
		Map<ChunkPos, ChunkLedger.Entry> entries = new LinkedHashMap<>();
		for (ChunkPos cp : participants) {
			ChunkLedger.Entry pe = OfflineProgression.LEDGER.get(world.getRegistryKey(), cp);
			if (pe == null) {
				return Outcome.rejected("participating chunk missing ledger at " + cp.x + "," + cp.z,
						participants);
			}
			long stamp = pe.stamp();
			long seen = pe.offsetSeen();
			if (stamp <= 0L || stamp < enabledSince || stamp > now || seen < 0L || seen > offset) {
				return Outcome.rejected("participating chunk ledger not baseline at " + cp.x + "," + cp.z,
						participants);
			}
			long owed = offset - seen;
			if (owed <= 0L) {
				return Outcome.rejected("participating chunk has no owed ticks at " + cp.x + "," + cp.z,
						participants);
			}
			entries.put(cp, pe);
			allowed = Math.min(allowed, owed);
		}
		if (allowed <= 0L) {
			return Outcome.rejected("no owed ticks available for component", participants);
		}

		boolean useJournal = participants.size() > 1;
		long txId = -1L;
		if (useJournal) {
			Journal.Snapshot before = buildJournalSnapshot(world, nodesByChunk, entries, null);
			txId = OfflineProgression.JOURNAL.beginIntent(world, before);
		}

		try {
		if (active.isEmpty()) {
			// All components quiescent: fast-forward/settle every participating chunk ledger.
			// Multi-chunk settlements are journaled like active batches so the cluster's ledger
			// progress stays crash-consistent across chunks.
			Map<ChunkPos, long[]> targets = new LinkedHashMap<>();
			for (Map.Entry<ChunkPos, ChunkLedger.Entry> ce : entries.entrySet()) {
				targets.put(ce.getKey(), new long[]{now, offset});
			}
			if (useJournal) {
				OfflineProgression.JOURNAL.fire(Journal.Stage.AFTER_TICKS_BEFORE_COMPLETE, txId);
				Journal.Snapshot after = buildJournalSnapshot(world, nodesByChunk, entries, targets);
				OfflineProgression.JOURNAL.writeComplete(world, txId, after);
			}
			applyTargets(world, entries, targets);
			if (useJournal) {
				OfflineProgression.JOURNAL.registerApplied(world, txId);
			}
			return Outcome.quiescent(participants);
		}
		active.sort(Comparator.comparingInt(a -> a.node.order));

		long done = 0L;
		boolean stop = false;
		try {
			while (done < allowed && !stop) {
				for (Active a : active) {
					boolean can;
					try {
						can = a.handler().canTick(world, a.be());
					} catch (Throwable t) {
						OfflineProgression.LOGGER.error(
								"Replay pre-check failed at {} in {}; chunk replay stopped",
								a.be().getPos(), world.getRegistryKey(), t);
						OfflineProgression.DIAG.handlerErrors.incrementAndGet();
						rec.addBe(a.be().getPos(), typeId(a.be()), a.handler().id(), "failed", 0L,
								"canTick threw " + t.getClass().getSimpleName());
						can = false;
					}
					if (!can) {
						// Do not tick any block entity for this step: nothing partially advances.
						rec.addBe(a.be().getPos(), typeId(a.be()), a.handler().id(), "failed", 0L,
								"canTick=false");
						stop = true;
						break;
					}
				}
				if (stop) {
					break;
				}
				boolean failed = false;
				long virtualTime = liveTime + 1L + done;
				try (ReplayContext.Scope ignored = ReplayContext.begin(world, virtualTime)) {
					for (Active a : active) {
						try {
							a.handler().tickOnce(world, a.be());
						} catch (Throwable t) {
							// Never re-run a tick that threw: count it as applied for every block
							// entity in this step (the others still receive their tick) and stop
							// this chunk's replay.
							OfflineProgression.LOGGER.error(
									"Replay tick threw at {} in {}; tick counted and chunk replay stopped",
									a.be().getPos(), world.getRegistryKey(), t);
							OfflineProgression.DIAG.handlerErrors.incrementAndGet();
							rec.addBe(a.be().getPos(), typeId(a.be()), a.handler().id(), "failed", 0L,
									"tick threw " + t.getClass().getSimpleName());
							failed = true;
						}
					}
				}
				done++;
				if (failed) {
					stop = true;
				}
			}
		} finally {
			// Normalize transient hopper tick times back to the live timeline so the next live
			// tick's cross-hopper ordering comparisons see the same values vanilla would.
			setLastTickTime(participatingHoppers, liveTime);
		}
		// Compute target ledger values for every participating chunk. Progress is advanced only
		// after the COMPLETE journal record is durable, and chunk serialization acknowledges the
		// applied overlay only once the corresponding chunk NBT is written. A zero-progress batch
		// forfeits (settles) the cluster inside the same journal transaction so the journal's
		// target ledgers always match the in-memory ledgers even across a crash.
		boolean forfeit = done <= 0L;
		Map<ChunkPos, long[]> targets = new LinkedHashMap<>();
		for (Map.Entry<ChunkPos, ChunkLedger.Entry> ce : entries.entrySet()) {
			ChunkLedger.Entry pe = ce.getValue();
			long newStamp;
			long newSeen;
			if (forfeit) {
				newStamp = now;
				newSeen = offset;
			} else {
				newStamp = pe.stamp() + done;
				newSeen = pe.offsetSeen() + done;
				if (newSeen >= offset) {
					newStamp = now;
					newSeen = offset;
				}
			}
			targets.put(ce.getKey(), new long[]{newStamp, newSeen});
		}
		if (useJournal) {
			OfflineProgression.JOURNAL.fire(Journal.Stage.AFTER_TICKS_BEFORE_COMPLETE, txId);
			Journal.Snapshot after = buildJournalSnapshot(world, nodesByChunk, entries, targets);
			OfflineProgression.JOURNAL.writeComplete(world, txId, after);
		}
		applyTargets(world, entries, targets);
		if (useJournal) {
			OfflineProgression.JOURNAL.registerApplied(world, txId);
		}
		if (forfeit) {
			return Outcome.forfeited(participants);
		}
		for (Active a : active) {
			if (done > 0L) {
				rec.addBe(a.be().getPos(), typeId(a.be()), a.handler().id(), "replayed", done, null);
				rec.addHandlerTicks(a.handler().id(), done);
			}
		}
		return Outcome.active(done, participants);
		} catch (Journal.CrashSimulationException crash) {
			throw crash;
		} catch (java.io.IOException ioe) {
			// Durable journal writes already failed closed.
			throw ioe;
		} catch (RuntimeException | Error t) {
			if (useJournal && OfflineProgression.JOURNAL.isHealthy()) {
				// A transaction was started (and chunks may have been ticked in memory) but could not
				// be committed: fail closed so recovery rolls back consistently on the next load.
				OfflineProgression.JOURNAL.fail("replay failed after journal INTENT", t);
			}
			throw t;
		}
	}

	private static void applyTargets(ServerWorld world, Map<ChunkPos, ChunkLedger.Entry> entries,
			Map<ChunkPos, long[]> targets) {
		for (Map.Entry<ChunkPos, long[]> ce : targets.entrySet()) {
			ChunkLedger.Entry pe = entries.get(ce.getKey());
			pe.setStamp(ce.getValue()[0]);
			pe.setOffsetSeen(ce.getValue()[1]);
			OfflineProgression.LEDGER.markLedgerDirty(world, pe);
			markDirty(world, ce.getKey());
		}
	}

	private static Journal.Snapshot buildJournalSnapshot(ServerWorld world,
			Map<ChunkPos, Set<BlockPos>> nodesByChunk, Map<ChunkPos, ChunkLedger.Entry> entries,
			Map<ChunkPos, long[]> targets) {
		List<Journal.ChunkSnapshot> chunks = new ArrayList<>();
		for (Map.Entry<ChunkPos, Set<BlockPos>> ce : nodesByChunk.entrySet()) {
			ChunkPos cp = ce.getKey();
			ChunkLedger.Entry entry = entries.get(cp);
			long stamp = entry.stamp();
			long seen = entry.offsetSeen();
			if (targets != null) {
				long[] t = targets.get(cp);
				stamp = t[0];
				seen = t[1];
			}
			chunks.add(Journal.snapChunk(world, entry, new ArrayList<>(ce.getValue()), stamp, seen));
		}
		return new Journal.Snapshot(chunks);
	}

	private static void setLastTickTime(List<HopperBlockEntity> hoppers, long time) {
		for (HopperBlockEntity hopper : hoppers) {
			((HopperBlockEntityAccessor) (Object) hopper).offlineprogression$setLastTickTime(time);
		}
	}

	private static String typeId(BlockEntity be) {
		Identifier id = Registries.BLOCK_ENTITY_TYPE.getId(be.getType());
		return id != null ? id.toString() : "unknown";
	}
}
