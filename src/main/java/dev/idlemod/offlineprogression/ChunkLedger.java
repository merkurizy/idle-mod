package dev.idlemod.offlineprogression;

import net.minecraft.block.BarrelBlock;
import net.minecraft.block.BlockEntityProvider;
import net.minecraft.block.BlockState;
import net.minecraft.block.ChestBlock;
import net.minecraft.block.TrappedChestBlock;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.BlockEntityType;
import net.minecraft.block.entity.ChestBlockEntity;
import net.minecraft.block.entity.TrappedChestBlockEntity;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtList;
import net.minecraft.registry.RegistryKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.ChunkStatus;
import net.minecraft.world.chunk.WorldChunk;

import java.util.Arrays;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Per-chunk time ledger.
 *
 * <p>Downtime-only model:
 * <ul>
 *   <li>{@code stamp}: clock-domain time up to which the chunk's state is accounted for
 *       ({@code now() = gameTime + offset}). Diagnostic/bookkeeping; debt is driven by
 *       {@code offsetSeen}.</li>
 *   <li>{@code offsetSeen}: clock offset (accumulated downtime) already accounted for this chunk.
 *       The payable offline time is {@code owed = clock.offset() - offsetSeen}. Online time spent
 *       unloaded or non-block-ticking does not increase {@code offset}, so it is never paid.</li>
 *   <li>Unloaded chunk: neither value moves; if the server was down, {@code offset} grew and the
 *       chunk owes the new downtime.</li>
 *   <li>Loaded + block-ticking chunk: every live tick advances {@code stamp} by 1 (in lockstep
 *       with game time) but never {@code offsetSeen}, so live ticks neither create nor pay owed
 *       downtime.</li>
 *   <li>Replay: each replayed tick pays one tick: {@code stamp += 1}, {@code offsetSeen += 1}.
 *       When {@code offsetSeen == offset} the chunk settles ({@code stamp = now}). Quiescent or
 *       unsupported chunks settle in one step (fast-forward / forfeit).</li>
 *   <li>Baseline: a missing/old stamp, a chunk from an older mod version without
 *       {@code offsetSeen}, or a clock reset ({@code stamp < enabledSince}, {@code stamp > now},
 *       {@code offsetSeen > offset}) resets the chunk to {@code stamp = now, offsetSeen = offset}:
 *       fail closed, no catch-up.</li>
 * </ul>
 *
 * <p>Persisted layout (schema version 3, chunk NBT root compound):
 * <ul>
 *   <li>{@code offlineprogression:ledger_version} (int) = {@link #SCHEMA_VERSION}</li>
 *   <li>{@code offlineprogression:stamp} (long)</li>
 *   <li>{@code offlineprogression:offset_seen} (long)</li>
 *   <li>{@code offlineprogression:epoch} (list of {pos, type}) only when non-empty</li>
 * </ul>
 * Schema 3 epochs (and snapshots written by this version) include passive inventories
 * (chests/barrels) in addition to replayable block entities. Schema 1/2 chunks are still adopted
 * for the existing furnace/brewing handlers, but their epochs are marked incomplete: a connected
 * component that needs a hopper or passive container is not replayed from an old epoch until a
 * fresh schema-3 epoch is captured (no unpaid debt) or the chunk is baselined. A schema-1 chunk
 * with both counters is adopted as-is and rewritten with the version key on its next save. Chunks
 * with missing/incomplete keys baseline (no catch-up). Malformed values, malformed epoch data, or
 * an unknown newer schema version fail closed (baseline, empty epoch) with a log line.
 *
 * <p>Save cost: chunks are only marked dirty when {@code offsetSeen} or the epoch actually changes
 * (baseline, replay, settle, forfeit, supported block entity added/removed). Advancing {@code stamp}
 * during live play does not dirty the chunk, because the persisted {@code offsetSeen} remains
 * correct and a stale stamp never creates debt. On save the ledger only dirties chunks in the
 * {@code dirty} set instead of every loaded chunk.
 *
 * <p>Thread-safety: deserialize (readStamp) may run off the server thread, so the maps are
 * concurrent and values are atomic/volatile. All simulation logic runs on the server thread.
 */
public final class ChunkLedger {
	public static final int SCHEMA_VERSION = 3;
	private static final String VERSION_KEY = OfflineProgression.MOD_ID + ":ledger_version";
	private static final String EPOCH_POS_KEY = "pos";
	private static final String EPOCH_TYPE_KEY = "type";

	/** One eligible block entity identity: block position packed as {@code BlockPos.asLong()} + type id. */
	public record EpochEntry(long pos, Identifier type) implements Comparable<EpochEntry> {
		@Override
		public int compareTo(EpochEntry other) {
			int c = Long.compare(this.pos, other.pos);
			return c != 0 ? c : this.type.compareTo(other.type);
		}
	}

	public static final class Entry {
		public final long pos;
		public final ChunkPos chunkPos;
		private final AtomicLong stamp = new AtomicLong();
		/** Clock offset already accounted for this chunk; -1 = unknown (old chunk without the key). */
		private final AtomicLong offsetSeen = new AtomicLong(-1L);
		/** Sorted epoch snapshot; null = none captured, empty = no supported block entities. */
		private volatile EpochEntry[] epoch;
		/** True when the epoch was captured with the schema-3 passive-inventory-aware snapshot. */
		private volatile boolean epochComplete;
		/** True when offsetSeen/epoch changed and the chunk must be saved to persist the ledger. */
		volatile boolean ledgerDirty;
		/** Journal marker read from this chunk's saved NBT (journal id + applied transaction ids). */
		private volatile long journalMarkerId;
		private volatile long[] journalMarkerTx = new long[0];

		volatile boolean queued;
		volatile long retryAt;

		Entry(ChunkPos chunkPos) {
			this.chunkPos = chunkPos;
			this.pos = chunkPos.toLong();
		}

		public long stamp() {
			return stamp.get();
		}

		public void setStamp(long value) {
			stamp.set(value);
		}

		public long addStamp(long delta) {
			return stamp.addAndGet(delta);
		}

		public long offsetSeen() {
			return offsetSeen.get();
		}

		public void setOffsetSeen(long value) {
			offsetSeen.set(value);
		}

		public long addOffsetSeen(long delta) {
			return offsetSeen.addAndGet(delta);
		}

		public EpochEntry[] epoch() {
			return epoch;
		}

		public void setEpoch(EpochEntry[] sortedEntries) {
			this.epoch = sortedEntries == null ? null : Arrays.copyOf(sortedEntries, sortedEntries.length);
		}

		public boolean epochComplete() {
			return epochComplete;
		}

		public void setEpochComplete(boolean complete) {
			this.epochComplete = complete;
		}

		public long journalMarkerId() {
			return journalMarkerId;
		}

		public long[] journalMarkerTx() {
			return journalMarkerTx.length == 0 ? journalMarkerTx : journalMarkerTx.clone();
		}

		void setJournalMarker(long id, long[] tx) {
			this.journalMarkerId = id;
			this.journalMarkerTx = tx == null || tx.length == 0 ? new long[0] : tx.clone();
		}

		public boolean queued() {
			return queued;
		}

		public long retryAt() {
			return retryAt;
		}
	}

	static final class WorldLedger {
		final ConcurrentHashMap<Long, Entry> entries = new ConcurrentHashMap<>();
		final Set<Long> active = ConcurrentHashMap.newKeySet();
		/** Positions whose entry needs a dirty mark before the next save. */
		final Set<Long> dirty = ConcurrentHashMap.newKeySet();
	}

	private final ConcurrentHashMap<RegistryKey<World>, WorldLedger> worlds = new ConcurrentHashMap<>();

	WorldLedger worldLedger(RegistryKey<World> key) {
		return worlds.get(key);
	}

	WorldLedger worldLedgerOrCreate(RegistryKey<World> key) {
		return worlds.computeIfAbsent(key, k -> new WorldLedger());
	}

	public Entry get(RegistryKey<World> key, ChunkPos pos) {
		WorldLedger wl = worlds.get(key);
		return wl == null ? null : wl.entries.get(pos.toLong());
	}

	public Entry getOrCreate(World world, ChunkPos pos) {
		WorldLedger wl = worldLedgerOrCreate(world.getRegistryKey());
		return wl.entries.computeIfAbsent(pos.toLong(), k -> new Entry(pos));
	}

	/** Records that the entry's persisted ledger values changed and the chunk must be saved. */
	public void markLedgerDirty(ServerWorld world, Entry e) {
		if (e == null) {
			return;
		}
		e.ledgerDirty = true;
		worldLedgerOrCreate(world.getRegistryKey()).dirty.add(e.pos);
	}

	/** Called at RETURN of ChunkSerializer.deserialize. Never throws. */
	public void readStamp(ServerWorld world, ChunkPos pos, NbtCompound tag) {
		try {
			long stamp = -1L;
			long offsetSeen = -1L;
			boolean corrupt = false;
			boolean legacy = false;
			int version = 0; // 0 = unversioned legacy layout
			if (tag != null) {
				if (tag.contains(VERSION_KEY)) {
					if (tag.contains(VERSION_KEY, NbtElement.INT_TYPE)) {
						version = tag.getInt(VERSION_KEY);
					} else {
						corrupt = true;
					}
				}
				if (!corrupt && version > SCHEMA_VERSION) {
					OfflineProgression.LOGGER.warn(
							"Chunk {} in {} has unsupported offlineprogression ledger version {} (supported <= {}); baselining without catch-up",
							pos, world.getRegistryKey(), version, SCHEMA_VERSION);
					corrupt = true;
				}
				if (!corrupt) {
					if (tag.contains(OfflineProgression.STAMP_KEY)) {
						if (tag.contains(OfflineProgression.STAMP_KEY, NbtElement.LONG_TYPE)) {
							stamp = tag.getLong(OfflineProgression.STAMP_KEY);
						} else {
							corrupt = true;
						}
					}
					if (tag.contains(OfflineProgression.OFFSET_SEEN_KEY)) {
						if (tag.contains(OfflineProgression.OFFSET_SEEN_KEY, NbtElement.LONG_TYPE)) {
							offsetSeen = tag.getLong(OfflineProgression.OFFSET_SEEN_KEY);
						} else {
							corrupt = true;
						}
					}
				}
				if (corrupt) {
					OfflineProgression.LOGGER.warn(
							"Chunk {} in {} has a malformed offlineprogression ledger; baselining without catch-up",
							pos, world.getRegistryKey());
					OfflineProgression.DIAG.ledgerCorruptReads.incrementAndGet();
					stamp = -1L;
					offsetSeen = -1L;
				} else if (version == 0 && stamp > 0L && offsetSeen >= 0L) {
					legacy = true;
					OfflineProgression.DIAG.ledgerLegacyReads.incrementAndGet();
				}
			}
			long markerId = 0L;
			long[] markerTx = new long[0];
			boolean markerBad = false;
			if (tag != null && tag.contains(OfflineProgression.JOURNAL_KEY)) {
				if (tag.contains(OfflineProgression.JOURNAL_KEY, NbtElement.COMPOUND_TYPE)) {
					NbtCompound jm = tag.getCompound(OfflineProgression.JOURNAL_KEY);
					if (jm.contains("journal", NbtElement.LONG_TYPE)
							&& jm.contains("tx", NbtElement.LIST_TYPE)) {
						long jid = jm.getLong("journal");
						NbtList list = jm.getList("tx", NbtElement.LONG_TYPE);
						if (jid == 0L || list.size() > 100_000) {
							markerBad = true;
						} else {
							long[] parsed = new long[list.size()];
							for (int i = 0; i < list.size(); i++) {
								NbtElement el = list.get(i);
								if (!(el instanceof net.minecraft.nbt.NbtLong ln)) {
									markerBad = true;
									break;
								}
								parsed[i] = ln.longValue();
							}
							if (!markerBad) {
								markerId = jid;
								markerTx = parsed;
							}
						}
					} else {
						markerBad = true;
					}
				} else {
					markerBad = true;
				}
			}
			if (markerBad) {
				OfflineProgression.LOGGER.warn(
						"Malformed offlineprogression journal marker for {} in {}; ignoring marker",
						pos, world.getRegistryKey());
				markerId = 0L;
				markerTx = new long[0];
			}
			Entry e = getOrCreate(world, pos);
			e.setJournalMarker(markerId, markerTx);
			boolean hadEpoch = e.epoch() != null;
			boolean wasComplete = e.epochComplete();
			if (corrupt) {
				// Fail closed for this session; captureEpoch/refreshEpochs may snapshot fresh after
				// the baseline (no old debt is paid).
				e.setEpoch(new EpochEntry[0]);
				e.setEpochComplete(false);
			} else if (version >= 3) {
				// Schema 3 epochs are complete snapshots including passive inventories and all
				// tickable block entities. An absent epoch key with a schema-3 version means the
				// persisted snapshot was empty; keep that empty frozen epoch so containers/machines
				// placed later cannot inherit old downtime across a reload.
				if (!hadEpoch) {
					e.setEpochComplete(true);
					if (tag != null && tag.contains(OfflineProgression.EPOCH_KEY)) {
						if (!readEpoch(tag, e, pos, world.getRegistryKey())) {
							e.setEpochComplete(false);
						}
					} else {
						e.setEpoch(new EpochEntry[0]);
					}
				} else if (wasComplete) {
					// The in-memory epoch is authoritative within a session; a same-session reload
					// may read older chunk NBT and must not replace a newer frozen epoch.
					e.setEpochComplete(true);
				} // else keep an incomplete legacy in-memory epoch incomplete (fail closed)
			} else {
				// Schema 0/1/2 epochs only covered tickable handlers present in those versions and
				// are incomplete for connected components (hoppers/passive containers), so they
				// always load as incomplete. Isolated furnace/brewing components may still replay
				// from them; connected components require a fresh schema-3 snapshot.
				if (!hadEpoch && tag != null && tag.contains(OfflineProgression.EPOCH_KEY)) {
					readEpoch(tag, e, pos, world.getRegistryKey());
				}
				if (!wasComplete) {
					e.setEpochComplete(false);
				}
			}
			e.setOffsetSeen(offsetSeen);
			if (stamp > 0L) {
				e.setStamp(stamp);
				OfflineProgression.DIAG.stampsRead.incrementAndGet();
			} else {
				// Missing, non-positive or corrupt: treat as pre-install. onChunkLoad/drain baselines it at now.
				e.setStamp(0L);
				OfflineProgression.DIAG.stampsMissing.incrementAndGet();
			}
			if (legacy) {
				OfflineProgression.LOGGER.debug(
						"Adopted unversioned offlineprogression ledger in chunk {} of {}", pos, world.getRegistryKey());
			}
			// The in-memory epoch is authoritative within a session; a same-session reload may
			// read older chunk NBT and must not replace a newer frozen epoch. On a fresh server
			// start the entry has no epoch yet and loads the persisted one.
		} catch (Throwable t) {
			OfflineProgression.LOGGER.error("Failed to read offlineprogression stamp for {} in {}",
					pos, world.getRegistryKey(), t);
		}
	}

	/** Parses the persisted epoch list; malformed content becomes an empty epoch (fail closed). */
	private static boolean readEpoch(NbtCompound tag, Entry e, ChunkPos pos, RegistryKey<World> key) {
		if (!tag.contains(OfflineProgression.EPOCH_KEY, NbtElement.LIST_TYPE)) {
			OfflineProgression.LOGGER.warn("Malformed offlineprogression epoch for {} in {}; treating as empty",
					pos, key);
			OfflineProgression.DIAG.ledgerCorruptReads.incrementAndGet();
			e.setEpoch(new EpochEntry[0]);
			return false;
		}
		NbtList list = tag.getList(OfflineProgression.EPOCH_KEY, NbtElement.COMPOUND_TYPE);
		EpochEntry[] parsed = new EpochEntry[list.size()];
		for (int i = 0; i < list.size(); i++) {
			NbtCompound c = list.getCompound(i);
			if (!c.contains(EPOCH_POS_KEY, NbtElement.LONG_TYPE)
					|| !c.contains(EPOCH_TYPE_KEY, NbtElement.STRING_TYPE)) {
				OfflineProgression.LOGGER.warn("Malformed offlineprogression epoch entry for {} in {}; treating as empty",
						pos, key);
				OfflineProgression.DIAG.ledgerCorruptReads.incrementAndGet();
				e.setEpoch(new EpochEntry[0]);
				return false;
			}
			Identifier type = Identifier.tryParse(c.getString(EPOCH_TYPE_KEY));
			if (type == null) {
				OfflineProgression.LOGGER.warn("Unknown offlineprogression epoch type '{}' for {} in {}; treating as empty",
						c.getString(EPOCH_TYPE_KEY), pos, key);
				OfflineProgression.DIAG.ledgerCorruptReads.incrementAndGet();
				e.setEpoch(new EpochEntry[0]);
				return false;
			}
			parsed[i] = new EpochEntry(c.getLong(EPOCH_POS_KEY), type);
		}
		Arrays.sort(parsed);
		e.setEpoch(parsed);
		return true;
	}

	/** Called at RETURN of ChunkSerializer.serialize. Must never throw. */
	public void writeStamp(ServerWorld world, ChunkPos pos, NbtCompound tag) {
		try {
			if (tag == null) {
				return;
			}
			Entry e = get(world.getRegistryKey(), pos);
			if (e != null && e.epoch() != null) {
				EpochEntry[] epoch = e.epoch();
				if (epoch.length == 0) {
					// Empty epochs are not persisted; remove any stale persisted list.
					tag.remove(OfflineProgression.EPOCH_KEY);
				} else {
					NbtList list = new NbtList();
					for (EpochEntry entry : epoch) {
						NbtCompound c = new NbtCompound();
						c.putLong(EPOCH_POS_KEY, entry.pos());
						c.putString(EPOCH_TYPE_KEY, entry.type().toString());
						list.add(c);
					}
					tag.put(OfflineProgression.EPOCH_KEY, list);
				}
			}
			// Record the journal transactions whose target state this chunk save carries. The marker
			// is only proof once the chunk NBT actually reaches disk, so the journal ACK is deferred
			// until the chunk is loaded with this marker (recovery treats it as idempotent overlay
			// otherwise).
			long markerJid = OfflineProgression.JOURNAL.markerJournalId(world);
			if (OfflineProgression.JOURNAL.isHealthy()) {
				long[] markerTx = markerJid != 0L
						? OfflineProgression.JOURNAL.appliedMarker(world, pos) : new long[0];
				if (markerJid != 0L && markerTx.length > 0) {
					NbtCompound jm = new NbtCompound();
					jm.putLong("journal", markerJid);
					NbtList txList = new NbtList();
					for (long id : markerTx) {
						txList.add(net.minecraft.nbt.NbtLong.of(id));
					}
					jm.put("tx", txList);
					tag.put(OfflineProgression.JOURNAL_KEY, jm);
				} else {
					tag.remove(OfflineProgression.JOURNAL_KEY);
				}
			}
			// While the journal is unhealthy, any existing journal marker is left untouched: the
			// journal file is not reconciled and its durable evidence must not be erased.
			long stamp;
			long offsetSeen;
			if (e != null && e.stamp() > 0L && e.offsetSeen() >= 0L) {
				stamp = e.stamp();
				offsetSeen = e.offsetSeen();
			} else if (OfflineProgression.CLOCK.isReady()) {
				long now = OfflineProgression.CLOCK.now();
				long offset = OfflineProgression.CLOCK.offset();
				if (e == null) {
					e = getOrCreate(world, pos);
				}
				if (e.stamp() <= 0L) {
					e.setStamp(now);
				}
				if (e.offsetSeen() < 0L) {
					e.setOffsetSeen(offset);
				}
				stamp = e.stamp();
				offsetSeen = e.offsetSeen();
			} else {
				return;
			}
			if (stamp > 0L && offsetSeen >= 0L) {
				tag.putLong(OfflineProgression.STAMP_KEY, stamp);
				tag.putLong(OfflineProgression.OFFSET_SEEN_KEY, offsetSeen);
				// An incomplete legacy epoch (schema 1/2, frozen while debt is pending) must not
				// be relabelled as a complete schema-3 snapshot: version 2 makes the next load mark
				// it incomplete again. Fresh snapshots (and entries with no epoch yet) write 3.
				boolean incompleteLegacy = e != null && e.epoch() != null && !e.epochComplete();
				tag.putInt(VERSION_KEY, incompleteLegacy ? 2 : SCHEMA_VERSION);
				OfflineProgression.DIAG.stampsWritten.incrementAndGet();
			}
			if (e != null) {
				// This chunk's current ledger values are now on disk.
				e.ledgerDirty = false;
				WorldLedger wl = worlds.get(world.getRegistryKey());
				if (wl != null) {
					wl.dirty.remove(pos.toLong());
				}
			}
			// The chunk NBT now contains the current block entity state, ledger and journal marker.
			// The journal ACK is deferred until the marker is read back from persisted chunk NBT.
		} catch (Throwable t) {
			if (t instanceof Journal.CrashSimulationException crash) {
				throw crash;
			}
			// ChunkMap#save already cleared needsSaving before serializing; a throw here would lose the chunk.
			OfflineProgression.LOGGER.error("Failed to write offlineprogression stamp for {} in {}",
					pos, world.getRegistryKey(), t);
		}
	}

	/** Fabric CHUNK_LOAD. Validates or baselines the entry; the epoch is captured by CatchupService. */
	public void onChunkLoad(ServerWorld world, WorldChunk chunk) {
		ChunkPos pos = chunk.getPos();
		WorldLedger wl = worldLedgerOrCreate(world.getRegistryKey());
		Entry e = wl.entries.computeIfAbsent(pos.toLong(), k -> new Entry(pos));
		wl.active.add(e.pos);
		e.retryAt = 0L;

		if (OfflineProgression.CLOCK.isReady()) {
			long stamp = e.stamp();
			long seen = e.offsetSeen();
			long now = OfflineProgression.CLOCK.now();
			long offset = OfflineProgression.CLOCK.offset();
			if (stamp <= 0L || stamp < OfflineProgression.CLOCK.enabledSince() || stamp > now
					|| seen < 0L || seen > offset) {
				// Pre-install / unstamped / new chunk / old chunk without offsetSeen / clock reset:
				// baseline at now with nothing owed, no catch-up. The baseline needs no eager save:
				// if the chunk is never saved it simply baselines again next time (still no debt),
				// and the values are written whenever the chunk is saved for any reason.
				e.setStamp(now);
				e.setOffsetSeen(offset);
			} else if (seen == offset) {
				// Nothing owed: settle the accounted stamp to now. Online time spent unloaded or
				// non-block-ticking accrues no offset and therefore pays nothing. A stale persisted
				// stamp never creates debt, so this does not dirty the chunk (no save needed).
				if (stamp != now) {
					e.setStamp(now);
				}
			}
		}
	}

	/** Fabric CHUNK_UNLOAD. Keeps the ledger entry so a pending serialize still writes the real stamp. */
	public void onChunkUnload(ServerWorld world, ChunkPos pos) {
		WorldLedger wl = worlds.get(world.getRegistryKey());
		if (wl != null) {
			wl.active.remove(pos.toLong());
		}
	}

	public boolean isActive(ServerWorld world, long pos) {
		WorldLedger wl = worlds.get(world.getRegistryKey());
		return wl != null && wl.active.contains(pos);
	}

	/**
	 * Called at TAIL of World#tickBlockEntities for a ServerWorld.
	 * Advances stamps of loaded, block-ticking chunks by one tick. offsetSeen is untouched:
	 * live ticks never create or pay downtime debt.
	 */
	public void onWorldTick(ServerWorld world) {
		if (!OfflineProgression.CLOCK.isReady()) {
			return;
		}
		// 1.20.1: no getTickManager(); rely on shouldTickBlocksInChunk checks below
		WorldLedger wl = worlds.get(world.getRegistryKey());
		if (wl == null || wl.active.isEmpty()) {
			return;
		}
		long enabledSince = OfflineProgression.CLOCK.enabledSince();
		long offset = OfflineProgression.CLOCK.offset();
		long advanced = 0L;
		for (Long pos : wl.active) {
			if (!world.shouldTickBlocksInChunk(pos)) {
				continue;
			}
			Entry e = wl.entries.get(pos);
			if (e == null) {
				continue;
			}
			// Unstamped / pre-install / clock-reset entries are baselined by onChunkLoad or drain,
			// not incremented here.
			long stamp = e.stamp();
			long seen = e.offsetSeen();
			if (stamp <= 0L || stamp < enabledSince || seen < 0L || seen > offset) {
				continue;
			}
			long now = OfflineProgression.CLOCK.now();
			if (stamp > now) {
				continue;
			}
			e.addStamp(1L);
			advanced++;
		}
		if (advanced > 0L) {
			OfflineProgression.DIAG.liveTicks.addAndGet(advanced);
		}
	}

	/**
	 * Marks only the loaded chunks whose ledger actually changed (offsetSeen or epoch) dirty
	 * before a save, so their state is serialized together with the ledger. Stamp-only movement
	 * (live ticks) is not persisted eagerly: a stale stamp never creates debt, and offsetSeen is
	 * persisted atomically with block entity state whenever replay/settle/baseline changes it
	 * (those mutations also mark the chunk dirty immediately so an unload before save persists it).
	 */
	public void markDirtyLedgers(MinecraftServer server) {
		try {
			for (Map.Entry<RegistryKey<World>, WorldLedger> we : worlds.entrySet()) {
				ServerWorld world = server.getWorld(we.getKey());
				if (world == null) {
					continue;
				}
				WorldLedger wl = we.getValue();
				Iterator<Long> it = wl.dirty.iterator();
				while (it.hasNext()) {
					long pos = it.next();
					it.remove();
					Entry e = wl.entries.get(pos);
					if (e == null || !e.ledgerDirty) {
						continue;
					}
					Chunk chunk = world.getChunk(ChunkPos.getPackedX(pos), ChunkPos.getPackedZ(pos),
							ChunkStatus.FULL, false);
					if (chunk != null) {
						chunk.setNeedsSaving(true);
						OfflineProgression.DIAG.ledgerDirtyMarks.incrementAndGet();
					} else {
						// Not loaded: the chunk was marked dirty when the ledger changed, so vanilla
						// saved it on unload. Drop the pending flag.
						e.ledgerDirty = false;
					}
				}
			}
		} catch (Throwable t) {
			OfflineProgression.LOGGER.error("Failed to mark ledger chunks dirty before save", t);
		}
	}

	public int activeCount(RegistryKey<World> key) {
		WorldLedger wl = worlds.get(key);
		return wl == null ? 0 : wl.active.size();
	}

	public int entryCount(RegistryKey<World> key) {
		WorldLedger wl = worlds.get(key);
		return wl == null ? 0 : wl.entries.size();
	}

	public int dirtyCount(RegistryKey<World> key) {
		WorldLedger wl = worlds.get(key);
		return wl == null ? 0 : wl.dirty.size();
	}

	/**
	 * Schema-3 epochs include supported passive containers (chests, trapped chests, barrels) in
	 * addition to all replay handlers. They are not ticked, but connected components that use them
	 * as endpoints must prove they existed before the debt accrued.
	 */
	static boolean isSupportedPassive(BlockEntity be, BlockState state) {
		if (be == null || state == null) {
			return false;
		}
		return (be.getClass() == ChestBlockEntity.class && be.getType() == BlockEntityType.CHEST
					&& state.getBlock().getClass() == ChestBlock.class)
				|| (be.getClass() == TrappedChestBlockEntity.class
					&& be.getType() == BlockEntityType.TRAPPED_CHEST
					&& state.getBlock().getClass() == TrappedChestBlock.class)
				|| (be.getClass() == BarrelBlockEntity.class && be.getType() == BlockEntityType.BARREL
					&& state.getBlock().getClass() == BarrelBlock.class);
	}

	/** True when the block state would provide a vanilla block entity ticker for this BE type. */
	static boolean hasTicker(ServerWorld world, BlockState state, BlockEntity be) {
		if (!(state.getBlock() instanceof BlockEntityProvider provider)) {
			return false;
		}
		return provider.getTicker(world, state, (BlockEntityType) be.getType()) != null;
	}

	public void clear() {
		worlds.clear();
	}
}
