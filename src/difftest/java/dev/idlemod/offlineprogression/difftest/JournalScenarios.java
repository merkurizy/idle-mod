package dev.idlemod.offlineprogression.difftest;

import dev.idlemod.offlineprogression.ChunkLedger;
import dev.idlemod.offlineprogression.Journal;
import dev.idlemod.offlineprogression.OfflineProgression;
import dev.idlemod.offlineprogression.difftest.DiffTestRunner.CrashController;
import dev.idlemod.offlineprogression.difftest.DiffTestRunner.Delta;
import dev.idlemod.offlineprogression.difftest.DiffTestRunner.DiskState;
import dev.idlemod.offlineprogression.difftest.DiffTestRunner.Expect;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtList;
import net.minecraft.nbt.NbtLong;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.Direction;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.idlemod.offlineprogression.difftest.ScenarioBuilder.ss;

/** Stage 2 durable journal, crash recovery, partial save, corruption and compatibility tests. */
final class JournalScenarios {
	private static final int HEADER_BYTES = 24;
	private static final int RECORD_HEADER_BYTES = 16;

	private JournalScenarios() {
	}

	static void runAll(DiffTestRunner r) {
		crashTest(r, "journal_crash_after_intent_write", Journal.Stage.AFTER_INTENT_WRITE);
		crashTest(r, "journal_crash_after_ticks_before_complete", Journal.Stage.AFTER_TICKS_BEFORE_COMPLETE);
		crashTest(r, "journal_crash_after_complete_before_progress", Journal.Stage.AFTER_COMPLETE_BEFORE_PROGRESS);
		crashTest(r, "journal_crash_after_progress_before_ack_register",
				Journal.Stage.AFTER_PROGRESS_BEFORE_ACK_REGISTER);
		ackCrashTest(r);
		beforeRetireCrashTest(r);
		partialChunkSaveTest(r);
		compatibilityTest(r);
		corruptionSuite(r, "journal_corrupt_complete", Journal.Stage.AFTER_COMPLETE_BEFORE_PROGRESS);
		corruptionSuite(r, "journal_corrupt_intent", Journal.Stage.AFTER_INTENT_WRITE);
	}

	// ------------------------------------------------------------------ helpers

	private static void buildTwoChunkTransfer(ScenarioBuilder b) {
		b.placeChest(13, 1, 2, Direction.NORTH);
		b.placeHopper(13, 0, 2, Direction.EAST);
		b.placeChest(14, 0, 2, Direction.WEST);
		b.configureContainer(13, 1, 2, ss(0, Items.STONE, 64));
		b.configureHopper(13, 0, 2, 0);
	}

	private static List<ChunkPos> twoChunks(DiffTestRunner r) {
		return List.of(r.repPos(), new ChunkPos(r.repPos().x + 1, r.repPos().z));
	}

	private static Map<String, String> prepareTwoChunkReference(DiffTestRunner r, long ticks) {
		r.cleanupPair();
		ScenarioBuilder refB = r.newRefBuilder();
		ScenarioBuilder repB = r.newReplayBuilder();
		buildTwoChunkTransfer(refB);
		buildTwoChunkTransfer(repB);
		long baseTime = r.world().getTime();
		r.tickReference(r.refPos(), baseTime, ticks);
		Map<String, String> refAfter = r.snapshotRef();
		r.freshReplayEpoch(null);
		return refAfter;
	}

	private static void expectCrashDuringDrain(DiffTestRunner r, Journal.Stage stage) {
		CrashController crash = r.installCrash(stage);
		boolean threw = false;
		try {
			OfflineProgression.CATCHUP.drain(r.world(), 100_000L, 5_000_000_000L);
		} catch (Journal.CrashSimulationException e) {
			threw = true;
		} finally {
			r.clearCrashHook();
		}
		DiffTestRunner.check(threw && crash.hits.get() == 1,
				"expected simulated crash at " + stage + ", hits=" + crash.hits.get());
	}

	private static int countStone(DiffTestRunner r) {
		ScenarioBuilder b = r.newReplayBuilder();
		int total = 0;
		for (int[] p : new int[][]{{13, 1, 2}, {13, 0, 2}, {14, 0, 2}}) {
			var be = b.blockEntity(p[0], p[1], p[2]);
			if (be instanceof net.minecraft.inventory.Inventory inv) {
				for (int i = 0; i < inv.size(); i++) {
					var st = inv.getStack(i);
					if (st.isOf(Items.STONE)) {
						total += st.getCount();
					}
				}
			}
		}
		return total;
	}

	private static void assertJournalState(DiffTestRunner r, int pending, Boolean complete, int ackedChunk0) {
		DiffTestRunner.check(OfflineProgression.JOURNAL.isHealthy(), "journal should be healthy");
		DiffTestRunner.checkEquals(pending, OfflineProgression.JOURNAL.pendingTxCount(), "pending tx count");
		if (pending > 0) {
			Map<Long, Boolean> completed = OfflineProgression.JOURNAL.pendingTxCompleted();
			List<Long> ids = OfflineProgression.JOURNAL.pendingTxIds();
			DiffTestRunner.checkEquals(pending, ids.size(), "pending id count");
			if (complete != null) {
				for (Long id : ids) {
					DiffTestRunner.checkEquals(complete, completed.get(id), "pending tx completed flag");
				}
			}
			if (ackedChunk0 >= 0 && !ids.isEmpty()) {
				Set<Long> acked = OfflineProgression.JOURNAL.ackedChunksFor(ids.get(ids.size() - 1));
				int count = 0;
				for (Long c : acked) {
					if (c == r.repPos().toLong()) {
						count++;
					}
				}
				DiffTestRunner.checkEquals(ackedChunk0, count, "chunk0 acked flag");
			}
		}
	}

	// ------------------------------------------------------------------ crash at each journal stage

	private static void crashTest(DiffTestRunner r, String name, Journal.Stage stage) {
		r.test(name, () -> {
			long ticks = 100L;
			Map<String, String> refAfter = prepareTwoChunkReference(r, ticks);
			List<ChunkPos> chunks = twoChunks(r);
			Map<String, String> baselineSnapshot = r.snapshotReplay();
			DiskState baseline = r.captureDisk(chunks);
			long offsetBefore = OfflineProgression.CLOCK.offset();
			DiffTestRunner.checkEquals(ticks, OfflineProgression.CLOCK.addTicks(ticks), "added synthetic ticks");
			OfflineProgression.CATCHUP.enqueue(r.world(), r.repPos());
			expectCrashDuringDrain(r, stage);

			// Process restart from the pre-transaction disk state with the journal file on disk.
			r.reloadFromDisk(baseline, chunks);
			boolean rolledForward = stage == Journal.Stage.AFTER_COMPLETE_BEFORE_PROGRESS
					|| stage == Journal.Stage.AFTER_PROGRESS_BEFORE_ACK_REGISTER;
			assertJournalState(r, 1, rolledForward, 0);
			if (rolledForward) {
				DiffTestRunner.checkEquals(refAfter, r.snapshotReplay(), "recovery rolls forward to after-state");
				Delta d = r.drainQueue();
				DiffTestRunner.assertExpect(name + " rollforward drain", new Expect(0, 0, 0, 0, 0, 0), d);
				DiffTestRunner.checkEquals(0L, d.replayedReturned(), "rollforward does not replay again");
			} else {
				DiffTestRunner.checkEquals(baselineSnapshot, r.snapshotReplay(),
						"recovery rolls back to before-state");
				Delta d = r.drainQueue();
				DiffTestRunner.checkEquals(ticks, d.paid(), "drain pays full downtime after rollback");
				DiffTestRunner.checkEquals(ticks, d.replayedReturned(), "drain returned paid ticks");
				DiffTestRunner.assertExpect(name + " replay after rollback", Expect.active(ticks), d);
				DiffTestRunner.checkEquals(refAfter, r.snapshotReplay(), "replayed state equals reference");
				r.assertReplayHoppersNormalized(name);
				DiffTestRunner.checkEquals(64, countStone(r), "item conservation after rollback replay");
			}

			// Repeated restart without saving must recover to the same state without double applying.
			r.reloadFromDisk(baseline, chunks);
			DiffTestRunner.checkEquals(refAfter, r.snapshotReplay(), "repeated restart idempotent");
			Delta again = r.drainQueue();
			DiffTestRunner.assertExpect(name + " repeated drain", new Expect(0, 0, 0, 0, 0, 0), again);
			DiffTestRunner.checkEquals(refAfter, r.snapshotReplay(), "repeated restart state stable");

			// Saving both chunks records the transaction markers; reload confirms ACK and retires.
			DiskState saved = r.captureDisk(chunks);
			r.reloadFromDisk(saved, chunks);
			assertJournalState(r, 0, null, 0);
			DiffTestRunner.checkEquals(refAfter, r.snapshotReplay(), "state after ACK/retire reload");
			Delta settled = r.drainQueue();
			DiffTestRunner.assertExpect(name + " settled drain", new Expect(0, 0, 0, 0, 0, 0), settled);
			DiskState savedAgain = r.captureDisk(chunks);
			r.reloadFromDisk(savedAgain, chunks);
			assertJournalState(r, 0, null, 0);
			DiffTestRunner.checkEquals(refAfter, r.snapshotReplay(), "second reload idempotent");
			DiffTestRunner.checkEquals(offsetBefore + ticks, OfflineProgression.CLOCK.offset(),
					"clock offset unchanged by recovery");
			r.cleanupPair();
		});
	}

	private static void ackCrashTest(DiffTestRunner r) {
		r.test("journal_crash_after_ack_write", () -> {
			long ticks = 100L;
			Map<String, String> refAfter = prepareTwoChunkReference(r, ticks);
			List<ChunkPos> chunks = twoChunks(r);
			Delta d = r.replayTicks(ticks);
			DiffTestRunner.assertExpect("normal drain before ack crash", Expect.active(ticks), d);
			DiffTestRunner.checkEquals(refAfter, r.snapshotReplay(), "normal replay equals reference");
			assertJournalState(r, 1, true, 0);
			// Save both chunks: the chunk NBT tags now carry the journal marker for tx1.
			DiskState marked = r.captureDisk(chunks);

			// Restart and crash immediately after the first chunk's ACK record is durably appended.
			r.startProcess(marked);
			CrashController crash = r.installCrash(Journal.Stage.AFTER_ACK_WRITE);
			boolean threw = false;
			try {
				r.loadProcessChunks(marked, chunks);
			} catch (Journal.CrashSimulationException e) {
				threw = true;
			} finally {
				r.clearCrashHook();
			}
			DiffTestRunner.check(threw && crash.hits.get() == 1,
					"expected AFTER_ACK_WRITE crash during chunk load, hits=" + crash.hits.get());

			// Restart again from the same disk chunks; the first ACK must still be durable in the journal.
			r.startProcess(marked);
			OfflineProgression.JOURNAL.ensureLoaded(r.world());
			assertJournalState(r, 1, true, 1);
			r.loadProcessChunks(marked, chunks);
			assertJournalState(r, 0, null, 0);
			DiffTestRunner.checkEquals(refAfter, r.snapshotReplay(), "state after partial ACK recovery");
			DiffTestRunner.checkEquals(64, countStone(r), "item conservation after ack crash");
			Delta settled = r.drainQueue();
			DiffTestRunner.assertExpect("ack crash settled drain", new Expect(0, 0, 0, 0, 0, 0), settled);
			DiskState saved = r.captureDisk(chunks);
			r.reloadFromDisk(saved, chunks);
			assertJournalState(r, 0, null, 0);
			DiffTestRunner.checkEquals(refAfter, r.snapshotReplay(), "reload after ack crash idempotent");
			r.cleanupPair();
		});
	}

	private static void beforeRetireCrashTest(DiffTestRunner r) {
		r.test("journal_crash_before_retire_autoretire_and_compact", () -> {
			long ticks = 100L;
			Map<String, String> refAfter = prepareTwoChunkReference(r, ticks);
			List<ChunkPos> chunks = twoChunks(r);
			Delta d = r.replayTicks(ticks);
			DiffTestRunner.assertExpect("normal drain before retire crash", Expect.active(ticks), d);
			DiskState marked = r.captureDisk(chunks);
			OfflineProgression.JOURNAL.ensureLoaded(r.world());
			long journalIdBefore = OfflineProgression.JOURNAL.journalId();
			long nextTxBefore = OfflineProgression.JOURNAL.nextTxIdForTests();
			long txId = OfflineProgression.JOURNAL.pendingTxIds().get(0);

			r.startProcess(marked);
			CrashController crash = r.installCrash(Journal.Stage.BEFORE_RETIRE);
			boolean threw = false;
			try {
				r.loadProcessChunks(marked, chunks);
			} catch (Journal.CrashSimulationException e) {
				threw = true;
			} finally {
				r.clearCrashHook();
			}
			DiffTestRunner.check(threw && crash.hits.get() == 1,
					"expected BEFORE_RETIRE crash, hits=" + crash.hits.get());

			// Journal file now has INTENT+COMPLETE+ACK+ACK but no RETIRE record.
			byte[] file = r.readJournalBytes();
			DiffTestRunner.check(file.length > HEADER_BYTES, "journal retained records after BEFORE_RETIRE crash");
			r.startProcess(marked);
			OfflineProgression.JOURNAL.ensureLoaded(r.world());
			assertJournalState(r, 0, null, 0);
			DiffTestRunner.checkEquals(journalIdBefore, OfflineProgression.JOURNAL.journalId(),
					"journal id preserved across retire/compaction");
			DiffTestRunner.check(OfflineProgression.JOURNAL.nextTxIdForTests() > txId,
					"tx id high-water not reused after compaction");
			DiffTestRunner.check(OfflineProgression.JOURNAL.nextTxIdForTests() >= nextTxBefore,
					"tx high-water preserved");
			r.loadProcessChunks(marked, chunks);
			DiffTestRunner.checkEquals(refAfter, r.snapshotReplay(), "state after auto-retire load");
			Delta settled = r.drainQueue();
			DiffTestRunner.assertExpect("before retire settled drain", new Expect(0, 0, 0, 0, 0, 0), settled);
			DiskState saved = r.captureDisk(chunks);
			r.reloadFromDisk(saved, chunks);
			assertJournalState(r, 0, null, 0);
			DiffTestRunner.checkEquals(refAfter, r.snapshotReplay(), "reload after auto-retire idempotent");
			r.cleanupPair();
		});
	}

	private static void partialChunkSaveTest(DiffTestRunner r) {
		r.test("journal_partial_chunk_save_recovery", () -> {
			long ticks = 100L;
			Map<String, String> refAfter = prepareTwoChunkReference(r, ticks);
			List<ChunkPos> chunks = twoChunks(r);
			DiskState baseline = r.captureDisk(chunks);
			Delta d = r.replayTicks(ticks);
			DiffTestRunner.assertExpect("partial save normal replay", Expect.active(ticks), d);
			DiffTestRunner.checkEquals(refAfter, r.snapshotReplay(), "normal replay equals reference");
			assertJournalState(r, 1, true, 0);

			// Save only chunk 0: chunk 0 tag carries the marker and after-state, chunk 1 is still old.
			DiskState partial = r.saveChunks(baseline, List.of(chunks.get(0)));
			r.reloadFromDisk(partial, chunks);
			assertJournalState(r, 1, true, 1);
			DiffTestRunner.checkEquals(refAfter, r.snapshotReplay(),
					"partial save recovery restores both chunks to after-state");
			DiffTestRunner.checkEquals(64, countStone(r), "item conservation after partial save");
			Delta partialDrain = r.drainQueue();
			DiffTestRunner.assertExpect("partial save drain", new Expect(0, 0, 0, 0, 0, 0), partialDrain);

			// Save chunk 1 as well; next load confirms both chunks and retires the transaction.
			DiskState completed = r.saveChunks(partial, List.of(chunks.get(1)));
			r.reloadFromDisk(completed, chunks);
			assertJournalState(r, 0, null, 0);
			DiffTestRunner.checkEquals(refAfter, r.snapshotReplay(), "state after chunk 1 save and reload");
			DiskState saved = r.captureDisk(chunks);
			r.reloadFromDisk(saved, chunks);
			assertJournalState(r, 0, null, 0);
			DiffTestRunner.checkEquals(refAfter, r.snapshotReplay(), "partial save repeated reload idempotent");
			r.cleanupPair();
		});
	}

	private static void compatibilityTest(DiffTestRunner r) {
		r.test("journal_schema3_marker_compatibility", () -> {
			r.cleanupPair();
			r.clearProduction();
			long now = OfflineProgression.CLOCK.now();
			long offset = OfflineProgression.CLOCK.offset();
			Identifier hopperId = Identifier.tryParse("minecraft:hopper");
			ChunkPos p = new ChunkPos(r.repPos().x, r.repPos().z);

			// Schema-3 ledger tag from an older world without any journal marker.
			NbtCompound legacy = new NbtCompound();
			legacy.putInt("offlineprogression:ledger_version", 3);
			legacy.putLong(OfflineProgression.STAMP_KEY, now);
			legacy.putLong(OfflineProgression.OFFSET_SEEN_KEY, offset);
			NbtList epoch = new NbtList();
			NbtCompound ec = new NbtCompound();
			ec.putLong("pos", new net.minecraft.util.math.BlockPos(16, 100, 16).asLong());
			ec.putString("type", hopperId.toString());
			epoch.add(ec);
			legacy.put(OfflineProgression.EPOCH_KEY, epoch);
			OfflineProgression.LEDGER.readStamp(r.world(), p, legacy);
			ChunkLedger.Entry e = OfflineProgression.LEDGER.get(r.world().getRegistryKey(), p);
			DiffTestRunner.check(e != null && e.epochComplete(), "schema-3 ledger loaded complete");
			DiffTestRunner.checkEquals(now, e.stamp(), "schema-3 stamp loaded");
			DiffTestRunner.checkEquals(offset, e.offsetSeen(), "schema-3 offsetSeen loaded");
			DiffTestRunner.checkEquals(0L, e.journalMarkerId(), "no marker in legacy tag");
			DiffTestRunner.checkEquals(0, e.journalMarkerTx().length, "no marker tx in legacy tag");

			NbtCompound written = new NbtCompound();
			OfflineProgression.LEDGER.writeStamp(r.world(), p, written);
			DiffTestRunner.checkEquals(3, written.getInt("offlineprogression:ledger_version"),
					"schema-3 version preserved");
			DiffTestRunner.check(!written.contains(OfflineProgression.JOURNAL_KEY),
					"no journal marker written when nothing was applied");

			// Malformed marker is ignored safely; ledger fields still load and no marker is emitted.
			NbtCompound malformed = legacy.copy();
			NbtCompound jm = new NbtCompound();
			jm.putString("journal", "not-a-long");
			NbtList badTx = new NbtList();
			badTx.add(net.minecraft.nbt.NbtInt.of(7));
			jm.put("tx", badTx);
			malformed.put(OfflineProgression.JOURNAL_KEY, jm);
			OfflineProgression.LEDGER.clear();
			OfflineProgression.LEDGER.readStamp(r.world(), p, malformed);
			ChunkLedger.Entry e2 = OfflineProgression.LEDGER.get(r.world().getRegistryKey(), p);
			DiffTestRunner.check(e2 != null, "malformed marker ledger exists");
			DiffTestRunner.checkEquals(0L, e2.journalMarkerId(), "malformed marker ignored");
			DiffTestRunner.checkEquals(0, e2.journalMarkerTx().length, "malformed marker tx ignored");
			DiffTestRunner.checkEquals(now, e2.stamp(), "ledger stamp still read with malformed marker");
			DiffTestRunner.checkEquals(offset, e2.offsetSeen(), "ledger offsetSeen still read with malformed marker");
			NbtCompound rewritten = new NbtCompound();
			OfflineProgression.LEDGER.writeStamp(r.world(), p, rewritten);
			DiffTestRunner.check(!rewritten.contains(OfflineProgression.JOURNAL_KEY),
					"malformed marker does not propagate to next save");
			r.clearProduction();
			r.cleanupPair();
		});
	}

	// ------------------------------------------------------------------ corruption / fail closed

	private record Rec(int offset, int type, int len, int total) {
	}

	private static List<Rec> parseRecords(byte[] data) {
		List<Rec> out = new ArrayList<>();
		int pos = HEADER_BYTES;
		while (pos < data.length) {
			int type = readInt(data, pos + 4);
			int len = readInt(data, pos + 8);
			int total = RECORD_HEADER_BYTES + len;
			out.add(new Rec(pos, type, len, total));
			pos += total;
		}
		return out;
	}

	private static int readInt(byte[] data, int pos) {
		return ByteBuffer.wrap(data, pos, 4).getInt();
	}

	private static void putInt(byte[] data, int pos, int value) {
		ByteBuffer.wrap(data, pos, 4).putInt(value);
	}

	private static void putLong(byte[] data, int pos, long value) {
		ByteBuffer.wrap(data, pos, 8).putLong(value);
	}

	private record CorruptVariant(String name, byte[] bytes) {
	}

	private static List<CorruptVariant> corruptVariants(byte[] good, boolean completeJournal) {
		List<Rec> recs = parseRecords(good);
		int intentOff = recs.get(0).offset();
		int intentLen = recs.get(0).total();
		List<CorruptVariant> list = new ArrayList<>();
		list.add(new CorruptVariant("empty", new byte[0]));
		list.add(new CorruptVariant("truncated_header", Arrays.copyOf(good, 10)));
		byte[] b;
		b = good.clone();
		putInt(b, 0, 0x12345678);
		list.add(new CorruptVariant("bad_header_magic", b));
		b = good.clone();
		putInt(b, 4, 99);
		list.add(new CorruptVariant("bad_header_version", b));
		b = good.clone();
		putLong(b, 16, 0L);
		list.add(new CorruptVariant("bad_header_high_water", b));
		b = good.clone();
		putInt(b, intentOff, 0x12345678);
		list.add(new CorruptVariant("bad_record_magic", b));
		b = good.clone();
		putInt(b, intentOff + 8, 0x7fffffff);
		list.add(new CorruptVariant("bad_record_length", b));
		b = good.clone();
		putInt(b, intentOff + 12, readInt(b, intentOff + 12) ^ 0x55555555);
		list.add(new CorruptVariant("bad_record_crc", b));
		b = good.clone();
		putInt(b, intentOff + 4, 99);
		list.add(new CorruptVariant("unknown_record_type", b));
		list.add(new CorruptVariant("truncated_record_header",
				Arrays.copyOf(good, intentOff + 8)));
		list.add(new CorruptVariant("truncated_record_payload",
				Arrays.copyOf(good, intentOff + 10)));
		byte[] trailing = Arrays.copyOf(good, good.length + 5);
		trailing[good.length] = 1;
		list.add(new CorruptVariant("trailing_garbage", trailing));
		// Duplicate tx id: header + the same INTENT record twice.
		byte[] dup = new byte[HEADER_BYTES + intentLen * 2];
		System.arraycopy(good, 0, dup, 0, HEADER_BYTES);
		System.arraycopy(good, intentOff, dup, HEADER_BYTES, intentLen);
		System.arraycopy(good, intentOff, dup, HEADER_BYTES + intentLen, intentLen);
		list.add(new CorruptVariant("duplicate_tx_id", dup));
		if (completeJournal) {
			int completeOff = recs.get(1).offset();
			b = good.clone();
			putInt(b, completeOff + 4, 4); // RETIRE before any ACK
			list.add(new CorruptVariant("retire_before_all_acked", b));
		}
		return list;
	}

	private static void corruptionSuite(DiffTestRunner r, String prefix, Journal.Stage crashStage) {
		r.test(prefix + "_fail_closed", () -> {
			long ticks = 100L;
			Map<String, String> refAfter = prepareTwoChunkReference(r, ticks);
			List<ChunkPos> chunks = twoChunks(r);
			Map<String, String> baselineSnapshot = r.snapshotReplay();
			DiskState baseline = r.captureDisk(chunks);
			DiffTestRunner.checkEquals(ticks, OfflineProgression.CLOCK.addTicks(ticks), "added synthetic ticks");
			OfflineProgression.CATCHUP.enqueue(r.world(), r.repPos());
			expectCrashDuringDrain(r, crashStage);
			byte[] good = r.readJournalBytes();
			boolean complete = crashStage == Journal.Stage.AFTER_COMPLETE_BEFORE_PROGRESS;
			List<Rec> recs = parseRecords(good);
			DiffTestRunner.checkEquals(complete ? 2 : 1, recs.size(), "base journal record count");
			DiffTestRunner.checkEquals(1, recs.get(0).type(), "base journal INTENT record");
			if (complete) {
				DiffTestRunner.checkEquals(2, recs.get(1).type(), "base journal COMPLETE record");
			}
			List<CorruptVariant> variants = corruptVariants(good, complete);
			long baselineSeen0 = seenFromTag(baseline, chunks.get(0));
			long baselineSeen1 = seenFromTag(baseline, chunks.get(1));
			for (CorruptVariant variant : variants) {
				r.writeJournalBytes(variant.bytes());
				r.startProcess(baseline);
				r.loadProcessChunks(baseline, chunks);
				String label = prefix + "[" + variant.name() + "]";
				DiffTestRunner.check(!OfflineProgression.JOURNAL.isHealthy(),
						label + ": journal must be unhealthy");
				DiffTestRunner.check(OfflineProgression.JOURNAL.unhealthyReason() != null,
						label + ": unhealthy reason recorded");
				DiffTestRunner.checkEquals(0L, OfflineProgression.JOURNAL.markerJournalId(r.world()),
						label + ": marker journal id fail-closed");
				DiffTestRunner.checkEquals(baselineSnapshot, r.snapshotReplay(),
						label + ": no overlay applied on corrupt journal");
				ChunkLedger.Entry e0 = OfflineProgression.LEDGER.get(r.world().getRegistryKey(), chunks.get(0));
				ChunkLedger.Entry e1 = OfflineProgression.LEDGER.get(r.world().getRegistryKey(), chunks.get(1));
				DiffTestRunner.check(e0 != null && e1 != null, label + ": ledger entries exist");
				DiffTestRunner.checkEquals(baselineSeen0, e0.offsetSeen(), label + ": chunk0 ledger untouched");
				DiffTestRunner.checkEquals(baselineSeen1, e1.offsetSeen(), label + ": chunk1 ledger untouched");
				DiffTestRunner.checkEquals(0, OfflineProgression.LEDGER.dirtyCount(r.world().getRegistryKey()),
						label + ": no ledger dirtied");
				long stamp0 = e0.stamp();
				long stamp1 = e1.stamp();
				Delta d = r.drainQueueAllowingPending();
				DiffTestRunner.assertExpect(label, new Expect(0, 0, 0, 0, 0, 0), d);
				DiffTestRunner.checkEquals(0L, d.replayedReturned(), label + ": replay disabled");
				DiffTestRunner.checkEquals(baselineSnapshot, r.snapshotReplay(),
						label + ": state unchanged while unhealthy");
				DiffTestRunner.checkEquals(baselineSeen0, e0.offsetSeen(), label + ": ledger still untouched");
				DiffTestRunner.checkEquals(baselineSeen1, e1.offsetSeen(), label + ": ledger1 still untouched");
				DiffTestRunner.checkEquals(stamp0, e0.stamp(), label + ": stamp0 untouched");
				DiffTestRunner.checkEquals(stamp1, e1.stamp(), label + ": stamp1 untouched");
				DiffTestRunner.checkEquals(0, OfflineProgression.LEDGER.dirtyCount(r.world().getRegistryKey()),
						label + ": drain did not dirty ledgers");
				DiffTestRunner.check(OfflineProgression.CATCHUP.queuedCount(r.world().getRegistryKey()) > 0,
						label + ": queued work retained for a safe session");

				// writeStamp must leave an existing marker untouched while unhealthy.
				NbtCompound tag = new NbtCompound();
				tag.putInt("offlineprogression:ledger_version", 3);
				tag.putLong(OfflineProgression.STAMP_KEY, 123L);
				tag.putLong(OfflineProgression.OFFSET_SEEN_KEY, 45L);
				NbtCompound marker = new NbtCompound();
				marker.putLong("journal", 777L);
				NbtList markerTx = new NbtList();
				markerTx.add(NbtLong.of(9L));
				marker.put("tx", markerTx);
				tag.put(OfflineProgression.JOURNAL_KEY, marker);
				String beforeMarker = DiffTestRunner.canonical(tag.getCompound(OfflineProgression.JOURNAL_KEY));
				OfflineProgression.LEDGER.writeStamp(r.world(), chunks.get(0), tag);
				DiffTestRunner.check(tag.contains(OfflineProgression.JOURNAL_KEY, net.minecraft.nbt.NbtElement.COMPOUND_TYPE),
						label + ": marker key preserved");
				DiffTestRunner.checkEquals(beforeMarker,
						DiffTestRunner.canonical(tag.getCompound(OfflineProgression.JOURNAL_KEY)),
						label + ": existing marker left untouched");
				DiffTestRunner.check(Arrays.equals(variant.bytes(), r.readJournalBytes()),
						label + ": journal file left byte-identical");
			}
			r.cleanupPair();
			r.clearProduction();
		});
	}

	private static long seenFromTag(DiskState disk, ChunkPos cp) {
		NbtCompound tag = disk.chunks.get(cp).tag;
		return tag.getLong(OfflineProgression.OFFSET_SEEN_KEY);
	}
}
