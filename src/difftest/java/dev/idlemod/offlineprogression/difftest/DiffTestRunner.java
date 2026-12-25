package dev.idlemod.offlineprogression.difftest;

import dev.idlemod.offlineprogression.CatchupService;
import dev.idlemod.offlineprogression.ChunkLedger;
import dev.idlemod.offlineprogression.Diagnostics;
import dev.idlemod.offlineprogression.Journal;
import dev.idlemod.offlineprogression.OfflineProgression;
import dev.idlemod.offlineprogression.mixin.AbstractFurnaceBlockEntityAccessor;
import dev.idlemod.offlineprogression.mixin.BrewingStandBlockEntityAccessor;
import dev.idlemod.offlineprogression.mixin.HopperBlockEntityAccessor;
import dev.idlemod.offlineprogression.mixin.WorldAccessor;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.BrewingStandBlockEntity;
import net.minecraft.block.entity.HopperBlockEntity;
import net.minecraft.entity.Entity;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtList;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.ChunkSerializer;
import net.minecraft.world.chunk.BlockEntityTickInvoker;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.ChunkStatus;
import net.minecraft.world.chunk.WorldChunk;
import net.minecraft.world.level.ServerWorldProperties;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Test-only differential and fail-closed test runner for Stage 0/1.
 *
 * <p>For each differential scenario the same setup is built in two non-adjacent chunks: one arm
 * is ticked with the real vanilla block entity tickers in vanilla global ticker order with the
 * world time advanced exactly one tick per step; the other arm is replayed by the production
 * catch-up engine after synthetic downtime. Canonical block states and block entity NBT are
 * compared exactly. Fail-closed, epoch, persistence and regression checks are run afterwards.
 */
final class DiffTestRunner {
	static final int Y_MIN = 96;
	static final int Y_MAX = 108;

	private static final int MAX_ARM = 4;

	private final MinecraftServer server;
	private final ServerWorld world;
	private final ServerWorldProperties worldProps;
	private final ChunkPos refPos;
	private final ChunkPos repPos;
	private final int armLen;

	private final List<String> reportLines = new ArrayList<>();
	private int passed;
	private int failed;

	DiffTestRunner(MinecraftServer server) {
		this.server = server;
		this.world = server.getOverworld();
		this.worldProps = (ServerWorldProperties) world.getLevelProperties();
		List<ChunkPos> ready = readyChunks();
		StringBuilder readyLog = new StringBuilder();
		for (ChunkPos p : ready) {
			readyLog.append(' ').append(fmt(p));
		}
		log("Ready chunks:" + readyLog);
		Object[] selection = chooseArms(ready);
		this.refPos = (ChunkPos) selection[0];
		this.repPos = (ChunkPos) selection[1];
		this.armLen = (Integer) selection[2];
		log("Selected reference arm " + fmt(refPos) + ".." + fmt(new ChunkPos(refPos.x + armLen - 1, refPos.z))
				+ " and replay arm " + fmt(repPos) + ".." + fmt(new ChunkPos(repPos.x + armLen - 1, repPos.z))
				+ " (armLen=" + armLen + ", baseTime=" + world.getTime()
				+ ", offset=" + OfflineProgression.CLOCK.offset() + ")");
	}

	private List<ChunkPos> readyChunks() {
		List<ChunkPos> ready = new ArrayList<>();
		for (int radius = 0; radius <= 8; radius++) {
			for (int dx = -radius; dx <= radius; dx++) {
				for (int dz = -radius; dz <= radius; dz++) {
					if (Math.max(Math.abs(dx), Math.abs(dz)) != radius) {
						continue;
					}
					ChunkPos p = new ChunkPos(dx, dz);
					try {
						if (!OfflineProgression.CATCHUP.isReady(world, p)) {
							continue;
						}
						WorldChunk wc = (WorldChunk) world.getChunk(dx, dz, ChunkStatus.FULL, false);
						if (wc == null || !wc.getLevelType()
								.isAfter(net.minecraft.server.world.ChunkLevelType.BLOCK_TICKING)) {
							continue;
						}
						// ServerWorld.isChunkLoaded(long) is the entity-manager loaded check used by
						// vanilla tickers; block entity tickers are no-ops until it is true.
						if (!world.isChunkLoaded(p.toLong())) {
							continue;
						}
						ready.add(p);
					} catch (Throwable ignored) {
						// not ready
					}
				}
			}
		}
		ready.sort((a, b) -> {
			int c = Integer.compare(Math.max(Math.abs(a.x), Math.abs(a.z)), Math.max(Math.abs(b.x), Math.abs(b.z)));
			if (c != 0) {
				return c;
			}
			c = Integer.compare(Math.abs(a.x) + Math.abs(a.z), Math.abs(b.x) + Math.abs(b.z));
			if (c != 0) {
				return c;
			}
			c = Integer.compare(a.x, b.x);
			return c != 0 ? c : Integer.compare(a.z, b.z);
		});
		return ready;
	}

	private Object[] chooseArms(List<ChunkPos> ready) {
		java.util.Set<Long> readySet = new java.util.HashSet<>();
		for (ChunkPos p : ready) {
			readySet.add(p.toLong());
		}
		for (int len = MAX_ARM; len >= 2; len--) {
			List<ChunkPos> candidates = new ArrayList<>();
			for (ChunkPos p : ready) {
				boolean ok = true;
				for (int i = 1; i < len; i++) {
					if (!readySet.contains(new ChunkPos(p.x + i, p.z).toLong())) {
						ok = false;
						break;
					}
				}
				if (ok) {
					candidates.add(p);
				}
			}
			for (int i = 0; i < candidates.size(); i++) {
				for (int j = i + 1; j < candidates.size(); j++) {
					ChunkPos a = candidates.get(i);
					ChunkPos b = candidates.get(j);
					if (armsSeparated(a, b, len, 3)) {
						return new Object[]{a, b, len};
					}
				}
			}
		}
		throw new IllegalStateException("Need two separated ready chunk runs, found ready=" + ready);
	}

	private static boolean armsSeparated(ChunkPos a, ChunkPos b, int len, int minDist) {
		for (int i = 0; i < len; i++) {
			for (int j = 0; j < len; j++) {
				int dx = Math.abs((a.x + i) - (b.x + j));
				int dz = Math.abs(a.z - b.z);
				if (Math.max(dx, dz) < minDist) {
					return false;
				}
			}
		}
		return true;
	}

	int armLen() {
		return armLen;
	}

	List<ChunkPos> armChunks(ChunkPos origin) {
		List<ChunkPos> list = new ArrayList<>(armLen);
		for (int i = 0; i < armLen; i++) {
			list.add(new ChunkPos(origin.x + i, origin.z));
		}
		return list;
	}

	List<ChunkPos> refArm() {
		return armChunks(refPos);
	}

	List<ChunkPos> repArm() {
		return armChunks(repPos);
	}

	// ------------------------------------------------------------------ test lifecycle

	interface Body {
		void run() throws Exception;
	}

	void test(String name, Body body) {
		long start = System.nanoTime();
		try {
			body.run();
			passed++;
			String line = "PASS " + name + " (" + ((System.nanoTime() - start) / 1_000_000L) + " ms)";
			reportLines.add(line);
			log(line);
		} catch (Throwable t) {
			failed++;
			String line = "FAIL " + name + ": " + t;
			reportLines.add(line);
			log(line);
			for (StackTraceElement el : t.getStackTrace()) {
				String frame = "    at " + el;
				reportLines.add(frame);
				if (reportLines.size() > 0 && t.getStackTrace().length > 40 && el == t.getStackTrace()[39]) {
					reportLines.add("    ...");
					break;
				}
			}
			if (t.getCause() != null) {
				reportLines.add("  caused by: " + t.getCause());
			}
		} finally {
			try {
				cleanupPair();
			} catch (Throwable ignored) {
				// best effort
			}
			try {
				clearProduction();
			} catch (Throwable ignored) {
				// best effort
			}
			try {
				deleteJournalFile();
			} catch (Throwable ignored) {
				// best effort
			}
		}
	}

	boolean executeAll() {
		// A previous interrupted run may have left maxOfflineMinutes=0 on disk; always start
		// from the default harness config so synthetic tick helpers can add downtime.
		OfflineProgression.CONFIG.setMaxOfflineMinutes(1440L);
		OfflineProgression.CONFIG.setDeveloperLog(true);
		OfflineProgression.CONFIG.setDeveloperLogDetails(true);
		OfflineProgression.CONFIG.save();
		OfflineProgression.REPORT.setEnabled(true);
		OfflineProgression.REPORT.setDetailsEnabled(true);
		Scenarios.runAll(this);
		Stage2Scenarios.runAll(this);
		EdgeCaseScenarios.runAll(this);
		JournalScenarios.runAll(this);
		runRegressionChecks();
		return failed == 0;
	}

	void writeReport() {
		Path out = FabricLoader.getInstance().getGameDir().resolve("difftest-report.txt");
		List<String> lines = new ArrayList<>();
		lines.add("OfflineProgression Stage 2 differential + regression test report");
		lines.add("refChunks=" + refPos.x + "," + refPos.z + "..+" + (armLen - 1) + " replayChunks="
				+ repPos.x + "," + repPos.z + "..+" + (armLen - 1));
		lines.add("passed=" + passed + " failed=" + failed);
		lines.addAll(reportLines);
		try {
			Files.write(out, lines);
			OfflineProgression.LOGGER.info("DIFFTEST report written to {} (passed={}, failed={})", out, passed, failed);
		} catch (IOException e) {
			OfflineProgression.LOGGER.error("Failed to write difftest report", e);
		}
	}

	int failedCount() {
		return failed;
	}

	int passedCount() {
		return passed;
	}

	private static void log(String message) {
		OfflineProgression.LOGGER.info("DIFFTEST {}", message);
	}

	private static String fmt(ChunkPos pos) {
		return pos.x + "," + pos.z;
	}

	// ------------------------------------------------------------------ coordinates / builders

	ChunkPos refPos() {
		return refPos;
	}

	ChunkPos repPos() {
		return repPos;
	}

	ServerWorld world() {
		return world;
	}

	MinecraftServer server() {
		return server;
	}

	static BlockPos basePos(ChunkPos pos) {
		return new BlockPos(pos.getStartX() + 2, 100, pos.getStartZ() + 2);
	}

	ScenarioBuilder newRefBuilder() {
		return new ScenarioBuilder(world, basePos(refPos));
	}

	ScenarioBuilder newReplayBuilder() {
		return new ScenarioBuilder(world, basePos(repPos));
	}

	BlockPos refAbs(int x, int y, int z) {
		return basePos(refPos).add(x, y, z);
	}

	BlockPos repAbs(int x, int y, int z) {
		return basePos(repPos).add(x, y, z);
	}

	// ------------------------------------------------------------------ cleanup

	void cleanupPair() {
		for (ChunkPos p : refArm()) {
			cleanChunk(p);
		}
		for (ChunkPos p : repArm()) {
			cleanChunk(p);
		}
	}

	void cleanChunk(ChunkPos pos) {
		Chunk chunk = world.getChunk(pos.x, pos.z, ChunkStatus.FULL, false);
		if (chunk == null) {
			return;
		}
		int minX = pos.getStartX();
		int minZ = pos.getStartZ();
		for (int x = 0; x < 16; x++) {
			for (int z = 0; z < 16; z++) {
				for (int y = Y_MIN; y <= Y_MAX; y++) {
					BlockPos p = new BlockPos(minX + x, y, minZ + z);
					if (!world.getBlockState(p).isAir()) {
						world.removeBlock(p, false);
					}
				}
			}
		}
		Box box = new Box(minX, Y_MIN, minZ, minX + 16, Y_MAX + 1, minZ + 16);
		for (Entity e : world.getEntitiesByClass(Entity.class, box, entity -> true)) {
			e.discard();
		}
		if (chunk instanceof WorldChunk wc) {
			clearScheduled(wc.getBlockTickScheduler());
			clearScheduled(wc.getFluidTickScheduler());
		}
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	private static void clearScheduled(Object scheduler) {
		if (scheduler instanceof net.minecraft.world.tick.ChunkTickScheduler<?> cts) {
			((net.minecraft.world.tick.ChunkTickScheduler) cts).removeTicksIf(t -> true);
		}
	}

	// ------------------------------------------------------------------ production state

	void clearProduction() {
		OfflineProgression.JOURNAL.setHook(null);
		OfflineProgression.LEDGER.clear();
		OfflineProgression.CATCHUP.clear();
		OfflineProgression.JOURNAL.unload();
		try {
			OfflineProgression.JOURNAL.ensureLoaded(world);
			Path journalFile = OfflineProgression.JOURNAL.file();
			OfflineProgression.JOURNAL.unload();
			if (journalFile != null) {
				Files.deleteIfExists(journalFile);
				Files.deleteIfExists(journalFile.resolveSibling(journalFile.getFileName() + ".tmp"));
			}
			OfflineProgression.JOURNAL.ensureLoaded(world);
		} catch (Throwable t) {
			throw new RuntimeException("Failed to reset test journal", t);
		}
	}

	record Delta(long paid, long fastForwarded, long forfeited, long rejected, long unhandled, long errors,
			long enqueued, long replayedReturned) {
		static Delta of(Diagnostics d, long replayedReturned) {
			return new Delta(d.paidTicks.get(), d.fastForwardedTicks.get(), d.forfeitedTicks.get(),
					d.rejectedChunks.get(), d.unhandledChunks.get(), d.handlerErrors.get(),
					d.enqueuedChunks.get(), replayedReturned);
		}

		Delta minus(Delta before) {
			return new Delta(paid - before.paid, fastForwarded - before.fastForwarded,
					forfeited - before.forfeited, rejected - before.rejected, unhandled - before.unhandled,
					errors - before.errors, enqueued - before.enqueued, replayedReturned - before.replayedReturned);
		}
	}

	record Expect(long paid, long fastForwarded, long forfeited, long rejected, long unhandled, long errors) {
		Expect {
			if (errors < 0) {
				throw new IllegalArgumentException("negative errors");
			}
		}

		static Expect active(long ticks) {
			return new Expect(ticks, 0L, 0L, 0L, 0L, 0L);
		}

		static Expect quiescent(long ticks) {
			return new Expect(0L, ticks, 0L, 0L, 0L, 0L);
		}

		static Expect rejected(long ticks) {
			return new Expect(0L, 0L, ticks, 1L, 1L, 0L);
		}

		static Expect forfeited(long ticks) {
			return new Expect(0L, 0L, ticks, 0L, 1L, 0L);
		}

		Expect plus(long extraPaid, long extraFastForwarded) {
			return new Expect(paid + extraPaid, fastForwarded + extraFastForwarded, forfeited, rejected,
					unhandled, errors);
		}
	}

	private Delta snapshotDiag() {
		Diagnostics d = OfflineProgression.DIAG;
		return new Delta(d.paidTicks.get(), d.fastForwardedTicks.get(), d.forfeitedTicks.get(),
				d.rejectedChunks.get(), d.unhandledChunks.get(), d.handlerErrors.get(), d.enqueuedChunks.get(),
				0L);
	}

	Delta captureDiag() {
		return snapshotDiag();
	}

	static void assertExpect(String label, Expect expected, Delta actual) {
		if (actual.paid != expected.paid || actual.fastForwarded != expected.fastForwarded
				|| actual.forfeited != expected.forfeited || actual.rejected != expected.rejected
				|| actual.unhandled != expected.unhandled || actual.errors != expected.errors) {
			throw new AssertionError(label + ": diagnostics mismatch: expected paid=" + expected.paid
					+ " ff=" + expected.fastForwarded + " forfeited=" + expected.forfeited
					+ " rejected=" + expected.rejected + " unhandled=" + expected.unhandled
					+ " errors=" + expected.errors + " but got paid=" + actual.paid
					+ " ff=" + actual.fastForwarded + " forfeited=" + actual.forfeited
					+ " rejected=" + actual.rejected + " unhandled=" + actual.unhandled
					+ " errors=" + actual.errors);
		}
		long accounted = actual.paid + actual.fastForwarded + actual.forfeited;
		if (accounted != expected.paid + expected.fastForwarded + expected.forfeited) {
			throw new AssertionError(label + ": accounted ticks mismatch: paid+ff+forfeited=" + accounted);
		}
	}

	/** Fresh ledger entry, baseline and epoch capture for every chunk of the replay arm. */
	ChunkLedger.Entry freshReplayEpoch(Consumer<ChunkLedger.Entry> afterEpoch) {
		clearProduction();
		deleteJournalFile();
		List<ChunkPos> arm = repArm();
		List<ChunkLedger.Entry> entries = new ArrayList<>();
		for (ChunkPos cp : arm) {
			WorldChunk chunk = (WorldChunk) world.getChunk(cp.x, cp.z, ChunkStatus.FULL, false);
			if (chunk == null) {
				throw new IllegalStateException("Replay arm chunk not loaded: " + fmt(cp));
			}
			OfflineProgression.LEDGER.onChunkLoad(world, chunk);
			OfflineProgression.CATCHUP.captureEpoch(world, chunk);
			entries.add(OfflineProgression.LEDGER.getOrCreate(world, cp));
		}
		if (afterEpoch != null) {
			for (ChunkLedger.Entry e : entries) {
				afterEpoch.accept(e);
			}
		}
		for (int i = 0; i < arm.size(); i++) {
			if (arm.get(i).equals(repPos)) {
				return entries.get(i);
			}
		}
		throw new IllegalStateException("Replay chunk not in arm");
	}

	/** Adds synthetic downtime and drains the replay chunk (and any component participants). */
	Delta replayTicks(long ticks) {
		long added = OfflineProgression.CLOCK.addTicks(ticks);
		if (added != ticks) {
			throw new AssertionError("CLOCK.addTicks(" + ticks + ") added " + added
					+ "; check maxOfflineMinutes config");
		}
		Delta before = captureDiag();
		OfflineProgression.CATCHUP.enqueue(world, repPos);
		long returned = 0L;
		for (int i = 0; i < 256; i++) {
			long q = OfflineProgression.CATCHUP.queuedCount(world.getRegistryKey());
			if (q == 0L) {
				break;
			}
			returned += OfflineProgression.CATCHUP.drain(world, 100_000L, 5_000_000_000L);
		}
		if (OfflineProgression.CATCHUP.queuedCount(world.getRegistryKey()) != 0L) {
			throw new AssertionError("Catch-up queue did not drain to zero");
		}
		Delta after = captureDiag();
		Delta delta = after.minus(before);
		return new Delta(delta.paid, delta.fastForwarded, delta.forfeited, delta.rejected, delta.unhandled,
				delta.errors, delta.enqueued, returned);
	}

	/** Drains the currently queued chunks without adding clock ticks. */
	Delta drainQueue() {
		Delta before = captureDiag();
		long returned = 0L;
		for (int i = 0; i < 256; i++) {
			if (OfflineProgression.CATCHUP.queuedCount(world.getRegistryKey()) == 0L) {
				break;
			}
			returned += OfflineProgression.CATCHUP.drain(world, 100_000L, 5_000_000_000L);
		}
		if (OfflineProgression.CATCHUP.queuedCount(world.getRegistryKey()) != 0L) {
			throw new AssertionError("Catch-up queue did not drain to zero");
		}
		Delta delta = captureDiag().minus(before);
		return new Delta(delta.paid, delta.fastForwarded, delta.forfeited, delta.rejected, delta.unhandled,
				delta.errors, delta.enqueued, returned);
	}

	/** Best-effort drain for fail-closed checks where queued work must remain queued. */
	Delta drainQueueAllowingPending() {
		Delta before = captureDiag();
		long returned = 0L;
		for (int i = 0; i < 64; i++) {
			if (OfflineProgression.CATCHUP.queuedCount(world.getRegistryKey()) == 0L) {
				break;
			}
			returned += OfflineProgression.CATCHUP.drain(world, 100_000L, 5_000_000_000L);
		}
		Delta delta = captureDiag().minus(before);
		return new Delta(delta.paid, delta.fastForwarded, delta.forfeited, delta.rejected, delta.unhandled,
				delta.errors, delta.enqueued, returned);
	}

	// ------------------------------------------------------------------ reference ticking

	/**
	 * Ticks the reference chunk exactly like vanilla {@code World#tickBlockEntities} filtered to
	 * that chunk: pending tickers merge at the start of each tick, main list order is preserved,
	 * removed tickers are dropped, and tickers whose position is not block-ticking are skipped.
	 * World time is advanced one tick per step and restored afterwards.
	 */
	void tickReference(ChunkPos origin, long baseTime, long ticks) {
		List<ChunkPos> arm = armChunks(origin);
		WorldAccessor accessor = (WorldAccessor) (Object) world;
		for (long k = 1L; k <= ticks; k++) {
			worldProps.setTime(baseTime + k);
			List<BlockEntityTickInvoker> main = accessor.offlineprogression$blockEntityTickers();
			List<BlockEntityTickInvoker> pending = accessor.offlineprogression$pendingBlockEntityTickers();
			if (!pending.isEmpty()) {
				main.addAll(pending);
				pending.clear();
			}
			for (int i = 0; i < main.size(); ) {
				BlockEntityTickInvoker invoker = main.get(i);
				if (invoker == null) {
					i++;
					continue;
				}
				BlockPos p = invoker.getPos();
				boolean in = false;
				if (p != null) {
					ChunkPos tickChunk = new ChunkPos(p.getX() >> 4, p.getZ() >> 4);
					for (ChunkPos c : arm) {
						if (c.equals(tickChunk)) {
							in = true;
							break;
						}
					}
				}
				if (!in) {
					i++;
					continue;
				}
				if (invoker.isRemoved()) {
					main.remove(i);
					continue;
				}
				if (world.shouldTickBlockPos(p)) {
					invoker.tick();
				}
				i++;
			}
		}
		worldProps.setTime(baseTime);
	}

	// ------------------------------------------------------------------ snapshots / compare

	Map<String, String> snapshot(ChunkPos pos) {
		Map<String, String> map = new TreeMap<>();
		int minX = pos.getStartX();
		int minZ = pos.getStartZ();
		for (int x = 0; x < 16; x++) {
			for (int z = 0; z < 16; z++) {
				for (int y = Y_MIN; y <= Y_MAX; y++) {
					BlockPos p = new BlockPos(minX + x, y, minZ + z);
					BlockState state = world.getBlockState(p);
					BlockEntity be = world.getBlockEntity(p);
					if (state.isAir() && be == null) {
						continue;
					}
					String key = x + "," + y + "," + z;
					StringBuilder sb = new StringBuilder();
					sb.append("state=").append(state);
					if (be != null) {
						NbtCompound nbt = be.createNbt();
						nbt.remove("x");
						nbt.remove("y");
						nbt.remove("z");
						sb.append(" nbt=").append(canonical(nbt));
					} else if (state.hasBlockEntity()) {
						sb.append(" nbt=<missing>");
					}
					map.put(key, sb.toString());
				}
			}
		}
		return map;
	}

	Map<String, String> snapshotArm(ChunkPos origin) {
		Map<String, String> map = new TreeMap<>();
		int originX = origin.getStartX();
		int originZ = origin.getStartZ();
		for (int ci = 0; ci < armLen; ci++) {
			ChunkPos pos = new ChunkPos(origin.x + ci, origin.z);
			int minX = pos.getStartX();
			int minZ = pos.getStartZ();
			for (int x = 0; x < 16; x++) {
				for (int z = 0; z < 16; z++) {
					for (int y = Y_MIN; y <= Y_MAX; y++) {
						BlockPos p = new BlockPos(minX + x, y, minZ + z);
						BlockState state = world.getBlockState(p);
						BlockEntity be = world.getBlockEntity(p);
						if (state.isAir() && be == null) {
							continue;
						}
						String key = (minX + x - originX) + "," + y + "," + (minZ + z - originZ);
						StringBuilder sb = new StringBuilder();
						sb.append("state=").append(state);
						if (be != null) {
							NbtCompound nbt = be.createNbt();
							nbt.remove("x");
							nbt.remove("y");
							nbt.remove("z");
							sb.append(" nbt=").append(canonical(nbt));
						} else if (state.hasBlockEntity()) {
							sb.append(" nbt=<missing>");
						}
						map.put(key, sb.toString());
					}
				}
			}
		}
		return map;
	}

	Map<String, String> snapshotRef() {
		return snapshotArm(refPos);
	}

	Map<String, String> snapshotReplay() {
		return snapshotArm(repPos);
	}

	static void assertSnapshotsEqual(String label, Map<String, String> expected, Map<String, String> actual) {
		if (expected.equals(actual)) {
			return;
		}
		StringBuilder sb = new StringBuilder(label).append(": snapshots differ");
		int shown = 0;
		for (Map.Entry<String, String> e : expected.entrySet()) {
			String other = actual.get(e.getKey());
			if (other == null || !other.equals(e.getValue())) {
				sb.append("\n  ").append(e.getKey()).append("\n    ref: ").append(e.getValue())
						.append("\n    rep: ").append(other);
				if (++shown >= 8) {
					sb.append("\n  ...");
					break;
				}
			}
		}
		for (Map.Entry<String, String> e : actual.entrySet()) {
			if (!expected.containsKey(e.getKey())) {
				sb.append("\n  extra in rep ").append(e.getKey()).append(": ").append(e.getValue());
				if (++shown >= 12) {
					break;
				}
			}
		}
		throw new AssertionError(sb.toString());
	}

	static String canonical(NbtElement element) {
		if (element == null) {
			return "null";
		}
		if (element instanceof NbtCompound compound) {
			StringBuilder sb = new StringBuilder("{");
			TreeMap<String, NbtElement> sorted = new TreeMap<>();
			for (String key : compound.getKeys()) {
				sorted.put(key, compound.get(key));
			}
			boolean first = true;
			for (Map.Entry<String, NbtElement> e : sorted.entrySet()) {
				if (!first) {
					sb.append(',');
				}
				first = false;
				sb.append(e.getKey()).append('=').append(canonical(e.getValue()));
			}
			return sb.append('}').toString();
		}
		if (element instanceof NbtList list) {
			StringBuilder sb = new StringBuilder("[");
			for (int i = 0; i < list.size(); i++) {
				if (i > 0) {
					sb.append(',');
				}
				sb.append(canonical(list.get(i)));
			}
			return sb.append(']').toString();
		}
		return element.toString();
	}

	void assertReplayHoppersNormalized(String label) {
		long liveTime = world.getTime();
		int checked = 0;
		for (ChunkPos cp : repArm()) {
			int minX = cp.getStartX();
			int minZ = cp.getStartZ();
			for (int x = 0; x < 16; x++) {
				for (int z = 0; z < 16; z++) {
					for (int y = Y_MIN; y <= Y_MAX; y++) {
						BlockEntity be = world.getBlockEntity(new BlockPos(minX + x, y, minZ + z));
						if (be instanceof HopperBlockEntity hopper) {
							long last = ((HopperBlockEntityAccessor) (Object) hopper)
									.offlineprogression$lastTickTime();
							if (last != liveTime) {
								throw new AssertionError(label + ": hopper at " + hopper.getPos()
										+ " lastTickTime=" + last + " expected liveTime=" + liveTime);
							}
							checked++;
						}
					}
				}
			}
		}
	}

	// ------------------------------------------------------------------ differential driver

	void runDifferential(String name, long ticks, Consumer<ScenarioBuilder> setup, Expect expected,
			boolean expectStateChange, Runnable postCheck) {
		cleanupPair();
		ScenarioBuilder refBuilder = newRefBuilder();
		ScenarioBuilder repBuilder = newReplayBuilder();
		// Identical build sequence and block entity creation order on both arms.
		setup.accept(refBuilder);
		setup.accept(repBuilder);
		long baseTime = world.getTime();
		Map<String, String> refBefore = snapshotRef();
		tickReference(refPos, baseTime, ticks);
		if (world.getTime() != baseTime) {
			throw new AssertionError("World time not restored after reference ticking");
		}
		Map<String, String> refAfter = snapshotRef();
		if (expectStateChange && refBefore.equals(refAfter)) {
			throw new AssertionError(name + ": sanity check failed: reference arm did not change state; sample="
					+ refAfter.entrySet().stream().limit(6).toList());
		}
		if (!expectStateChange && !refBefore.equals(refAfter)) {
			throw new AssertionError(name + ": sanity check failed: reference arm changed state although unchanged was expected");
		}

		freshReplayEpoch(null);
		Delta delta = replayTicks(ticks);
		assertExpect(name, expected, delta);
		if (delta.enqueued < 1L || delta.enqueued > armLen) {
			throw new AssertionError(name + ": expected 1.." + armLen + " enqueued chunks, got "
					+ delta.enqueued);
		}
		if (delta.replayedReturned != delta.paid) {
			throw new AssertionError(name + ": drain returned " + delta.replayedReturned
					+ " but paidTicks delta is " + delta.paid);
		}
		assertSnapshotsEqual(name, refAfter, snapshotReplay());
		assertReplayHoppersNormalized(name);
		if (postCheck != null) {
			postCheck.run();
		}
		cleanupPair();
	}

	void runDifferential(String name, long ticks, Consumer<ScenarioBuilder> setup, Expect expected,
			boolean expectStateChange) {
		runDifferential(name, ticks, setup, expected, expectStateChange, null);
	}

	// ------------------------------------------------------------------ crash / disk simulation

	static final class SavedNode {
		final BlockPos pos;
		final BlockState state;
		final NbtCompound be;

		SavedNode(BlockPos pos, BlockState state, NbtCompound be) {
			this.pos = pos;
			this.state = state;
			this.be = be;
		}
	}

	static final class SavedChunk {
		final ChunkPos pos;
		final NbtCompound tag;
		final Map<Long, SavedNode> nodes;

		SavedChunk(ChunkPos pos, NbtCompound tag, Map<Long, SavedNode> nodes) {
			this.pos = pos;
			this.tag = tag;
			this.nodes = nodes;
		}
	}

	static final class DiskState {
		final Map<ChunkPos, SavedChunk> chunks;

		DiskState(Map<ChunkPos, SavedChunk> chunks) {
			this.chunks = chunks;
		}
	}

	SavedChunk captureChunk(ChunkPos cp) {
		WorldChunk wc = (WorldChunk) world.getChunk(cp.x, cp.z, ChunkStatus.FULL, false);
		if (wc == null) {
			throw new IllegalStateException("Chunk not loaded for disk capture: " + fmt(cp));
		}
		NbtCompound tag = ChunkSerializer.serialize(world, wc);
		Map<Long, SavedNode> nodes = new LinkedHashMap<>();
		int minX = cp.getStartX();
		int minZ = cp.getStartZ();
		for (int x = 0; x < 16; x++) {
			for (int z = 0; z < 16; z++) {
				for (int y = Y_MIN; y <= Y_MAX; y++) {
					BlockPos p = new BlockPos(minX + x, y, minZ + z);
					BlockState state = world.getBlockState(p);
					BlockEntity be = world.getBlockEntity(p);
					if (state.isAir() && be == null) {
						continue;
					}
					NbtCompound beNbt = null;
					if (be != null) {
						beNbt = be.createNbtWithId();
						beNbt.remove("x");
						beNbt.remove("y");
						beNbt.remove("z");
					}
					nodes.put(p.asLong(), new SavedNode(p.toImmutable(), state, beNbt));
				}
			}
		}
		return new SavedChunk(cp, tag, nodes);
	}

	/** Simulates a full save of the given chunks (ledger, journal marker and block state). */
	DiskState captureDisk(List<ChunkPos> chunks) {
		Map<ChunkPos, SavedChunk> map = new LinkedHashMap<>();
		for (ChunkPos cp : chunks) {
			map.put(cp, captureChunk(cp));
		}
		return new DiskState(map);
	}

	/** Simulates saving only the given chunks on top of a previously persisted disk state. */
	DiskState saveChunks(DiskState base, List<ChunkPos> chunks) {
		Map<ChunkPos, SavedChunk> map = new LinkedHashMap<>(base.chunks);
		for (ChunkPos cp : chunks) {
			map.put(cp, captureChunk(cp));
		}
		return new DiskState(map);
	}

	void restoreChunkLive(SavedChunk saved) {
		cleanChunk(saved.pos);
		for (SavedNode node : saved.nodes.values()) {
			world.setBlockState(node.pos, node.state, 0);
		}
		for (SavedNode node : saved.nodes.values()) {
			if (node.be == null) {
				continue;
			}
			BlockEntity be = world.getBlockEntity(node.pos);
			if (be == null) {
				throw new IllegalStateException("Restored block has no block entity at " + node.pos);
			}
			if (be instanceof AbstractFurnaceBlockEntity) {
				((AbstractFurnaceBlockEntityAccessor) (Object) be).offlineprogression$recipesUsed().clear();
			}
			if (be instanceof BrewingStandBlockEntity) {
				((BrewingStandBlockEntityAccessor) (Object) be)
						.offlineprogression$setSlotsEmptyLastTick(null);
			}
			be.readNbt(node.be.copy());
			be.markDirty();
		}
		int placed = 0;
		for (SavedNode node : saved.nodes.values()) {
			if (!world.getBlockState(node.pos).equals(node.state)) {
				throw new AssertionError("Restored block state mismatch at " + node.pos);
			}
			placed++;
		}
		if (placed != saved.nodes.size()) {
			throw new AssertionError("Restore placed " + placed + " of " + saved.nodes.size());
		}
	}

	void restoreLive(DiskState disk) {
		for (SavedChunk sc : disk.chunks.values()) {
			restoreChunkLive(sc);
		}
	}

	/** Simulates process loss: live world from disk, all transient production state dropped. */
	void startProcess(DiskState disk) {
		restoreLive(disk);
		OfflineProgression.LEDGER.clear();
		OfflineProgression.CATCHUP.clear();
		OfflineProgression.JOURNAL.unload();
	}

	/** Loads (already restored) chunks through the production chunk-load path in the given order. */
	void loadProcessChunks(DiskState disk, List<ChunkPos> loadOrder) {
		for (ChunkPos cp : loadOrder) {
			WorldChunk wc = (WorldChunk) world.getChunk(cp.x, cp.z, ChunkStatus.FULL, false);
			if (wc == null) {
				throw new IllegalStateException("Chunk not loaded for process reload: " + fmt(cp));
			}
			SavedChunk sc = disk.chunks.get(cp);
			if (sc == null) {
				throw new IllegalStateException("No persisted chunk state for " + fmt(cp));
			}
			OfflineProgression.LEDGER.readStamp(world, cp, sc.tag.copy());
			OfflineProgression.handleChunkLoad(world, wc);
		}
	}

	void reloadFromDisk(DiskState disk, List<ChunkPos> loadOrder) {
		startProcess(disk);
		loadProcessChunks(disk, loadOrder);
	}

	static final class CrashController implements Journal.Hook {
		final Journal.Stage stage;
		final AtomicInteger hits = new AtomicInteger();

		CrashController(Journal.Stage stage) {
			this.stage = stage;
		}

		@Override
		public void on(Journal.Stage s, long txId) {
			if (s == stage) {
				hits.incrementAndGet();
				throw new Journal.CrashSimulationException("simulated crash at " + s + " tx=" + txId);
			}
		}
	}

	CrashController installCrash(Journal.Stage stage) {
		CrashController c = new CrashController(stage);
		OfflineProgression.JOURNAL.setHook(c);
		return c;
	}

	void clearCrashHook() {
		OfflineProgression.JOURNAL.setHook(null);
	}

	Path journalPath() {
		return server.getSavePath(WorldSavePath.ROOT).resolve("offlineprogression-journal.bin");
	}

	byte[] readJournalBytes() {
		try {
			Path p = journalPath();
			return Files.exists(p) ? Files.readAllBytes(p) : new byte[0];
		} catch (IOException e) {
			throw new RuntimeException(e);
		}
	}

	void writeJournalBytes(byte[] bytes) {
		try {
			OfflineProgression.JOURNAL.unload();
			Path p = journalPath();
			if (p.getParent() != null) {
				Files.createDirectories(p.getParent());
			}
			Files.write(p, bytes);
		} catch (IOException e) {
			throw new RuntimeException(e);
		}
	}

	void deleteJournalFile() {
		try {
			OfflineProgression.JOURNAL.unload();
			Files.deleteIfExists(journalPath());
		} catch (IOException e) {
			throw new RuntimeException(e);
		}
	}

	// ------------------------------------------------------------------ helper assertions

	static void check(boolean condition, String message) {
		if (!condition) {
			throw new AssertionError(message);
		}
	}

	static void checkEquals(Object expected, Object actual, String message) {
		if (expected == null ? actual != null : !expected.equals(actual)) {
			throw new AssertionError(message + ": expected=" + expected + " actual=" + actual);
		}
	}

	void clearVolumeInChunk(ChunkPos pos) {
		cleanChunk(pos);
	}

	// ------------------------------------------------------------------ regression: commands/config

	private void runRegressionChecks() {
		test("regression_commands_and_config", () -> {
			cleanupPair();
			clearProduction();
			// Ensure clean default-ish config first.
			OfflineProgression.CONFIG.setMaxOfflineMinutes(1440L);
			OfflineProgression.CONFIG.setDeveloperLog(true);
			OfflineProgression.CONFIG.setDeveloperLogDetails(true);
			OfflineProgression.CONFIG.save();
			OfflineProgression.REPORT.setEnabled(true);
			OfflineProgression.REPORT.setDetailsEnabled(true);

			var source = server.getCommandSource();
			long offsetBefore = OfflineProgression.CLOCK.offset();
			check(server.getCommandManager().executeWithPrefix(source, "offline status") == 1,
					"/offline status should succeed");
			check(server.getCommandManager().executeWithPrefix(source, "offline config") == 1,
					"/offline config should succeed");
			check(server.getCommandManager().executeWithPrefix(source, "offline maxoffline 2") == 1,
					"/offline maxoffline 2 should succeed");
			checkEquals(2L, OfflineProgression.CONFIG.maxOfflineMinutes(), "maxoffline command value");
			Path cfgFile = OfflineProgression.CONFIG.file();
			check(cfgFile != null && Files.exists(cfgFile), "config file should exist after save");
			// Reload config from disk to verify persistence.
			OfflineProgression.CONFIG.load(FabricLoader.getInstance().getConfigDir());
			checkEquals(2L, OfflineProgression.CONFIG.maxOfflineMinutes(), "maxoffline reloaded from disk");
			long offsetBeforeCapped = OfflineProgression.CLOCK.offset();
			check(server.getCommandManager().executeWithPrefix(source, "offline simulate 10") == 1,
					"/offline simulate 10 with maxoffline 2 should succeed");
			checkEquals(2400L, OfflineProgression.CLOCK.offset() - offsetBeforeCapped,
					"/offline simulate 10 capped to 2 minutes (2400 ticks)");
			offsetBefore = OfflineProgression.CLOCK.offset();
			check(server.getCommandManager().executeWithPrefix(source, "offline devlog off") == 1,
					"/offline devlog off should succeed");
			check(!OfflineProgression.REPORT.isEnabled(), "devlog off should disable report");
			check(!OfflineProgression.CONFIG.developerLog(), "devlog off should persist config flag");
			check(server.getCommandManager().executeWithPrefix(source, "offline devlog details off") == 1,
					"/offline devlog details off should succeed");
			check(!OfflineProgression.REPORT.isDetailsEnabled(), "devlog details off should disable details");
			check(server.getCommandManager().executeWithPrefix(source, "offline devlog on") == 1,
					"/offline devlog on should succeed");
			check(OfflineProgression.REPORT.isEnabled(), "devlog on should enable report");
			check(server.getCommandManager().executeWithPrefix(source, "offline devlog details on") == 1,
					"/offline devlog details on should succeed");
			check(OfflineProgression.REPORT.isDetailsEnabled(), "devlog details on should enable details");
			check(server.getCommandManager().executeWithPrefix(source, "offline maxoffline 0") == 1,
					"/offline maxoffline 0 should succeed");
			checkEquals(0L, OfflineProgression.CONFIG.maxOfflineMinutes(), "maxoffline 0 value");
			check(server.getCommandManager().executeWithPrefix(source, "offline simulate 1") == 1,
					"/offline simulate 1 should succeed");
			checkEquals(offsetBefore, OfflineProgression.CLOCK.offset(),
					"simulate must add 0 ticks when maxOfflineMinutes=0");
			check(server.getCommandManager().executeWithPrefix(source, "offline maxoffline 1440") == 1,
					"/offline maxoffline 1440 should succeed");
			checkEquals(1440L, OfflineProgression.CONFIG.maxOfflineMinutes(), "maxoffline restored");
			clearProduction();
			check(server.getCommandManager().executeWithPrefix(source, "offline simulate 1") == 1,
					"/offline simulate 1 should succeed with default cap");
			long added = OfflineProgression.CLOCK.offset() - offsetBefore;
			checkEquals(1200L, added, "simulate 1 minute should add 1200 ticks");
			clearProduction();
			check(server.getCommandManager().executeWithPrefix(source, "offline catchup") == 1,
					"/offline catchup should succeed");
			clearProduction();
			// Defaults restored for remaining checks / future runs.
			OfflineProgression.CONFIG.setMaxOfflineMinutes(1440L);
			OfflineProgression.CONFIG.setDeveloperLog(true);
			OfflineProgression.CONFIG.setDeveloperLogDetails(true);
			OfflineProgression.CONFIG.save();
			OfflineProgression.REPORT.setEnabled(true);
			OfflineProgression.REPORT.setDetailsEnabled(true);
		});
	}
}
