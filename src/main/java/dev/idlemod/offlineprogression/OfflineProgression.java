package dev.idlemod.offlineprogression;

import dev.idlemod.offlineprogression.handler.BrewingStandReplay;
import dev.idlemod.offlineprogression.handler.FurnaceReplay;
import dev.idlemod.offlineprogression.handler.HopperReplay;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.chunk.WorldChunk;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Entry point and wiring.
 *
 * Events:
 * - SERVER_STARTED  -> reload config, load clock, compute downtime, refresh epochs of chunks without pending owed
 * - BEFORE_SAVE / SERVER_STOPPING -> refresh epochs without pending owed, mark only ledger-dirty chunks, save clock
 * - CHUNK_LOAD      -> initialize/baseline ledger entry, capture/preserve BE epoch, enqueue for catch-up
 * - CHUNK_UNLOAD    -> mark chunk inactive (entry kept for pending serialize)
 * - END_WORLD_TICK  -> drain catch-up queue
 * - SERVER_STOPPED  -> clear session state (integrated server may open another world)
 */
public final class OfflineProgression implements ModInitializer {
	public static final String MOD_ID = "offlineprogression";
	public static final String STAMP_KEY = MOD_ID + ":stamp";
	public static final String OFFSET_SEEN_KEY = MOD_ID + ":offset_seen";
	public static final String EPOCH_KEY = MOD_ID + ":epoch";
	public static final String JOURNAL_KEY = MOD_ID + ":journal";
	public static final Logger LOGGER = LoggerFactory.getLogger("OfflineProgression");

	public static final ModConfig CONFIG = new ModConfig();
	public static final Diagnostics DIAG = new Diagnostics();
	public static final SimClock CLOCK = new SimClock();
	public static final ChunkLedger LEDGER = new ChunkLedger();
	public static final Journal JOURNAL = new Journal();
	public static final CatchupService CATCHUP = new CatchupService();
	public static final ProgressReporter REPORT = new ProgressReporter();

	@Override
	public void onInitialize() {
		CONFIG.load(FabricLoader.getInstance().getConfigDir());
		applyConfig();
		CATCHUP.registerHandler(new FurnaceReplay());
		CATCHUP.registerHandler(new BrewingStandReplay());
		CATCHUP.registerHandler(new HopperReplay());

		ServerLifecycleEvents.SERVER_STARTED.register(server -> {
			// Re-read config on every world start so edits made before reopening a world apply
			// (integrated server can open another world in the same JVM).
			CONFIG.load(FabricLoader.getInstance().getConfigDir());
			applyConfig();
			CLOCK.onServerStarted(server);
			JOURNAL.ensureLoaded(server.getOverworld());
			if (!JOURNAL.isHealthy()) {
				LOGGER.error("OfflineProgression journal is unhealthy ({}); offline replay is disabled fail-closed",
						JOURNAL.unhealthyReason());
			}
			REPORT.onServerStarted(server);
			// Chunks loaded before the clock was ready (spawn chunks) skipped the epoch decision in
			// captureEpoch; decide now: pending owed keeps the persisted epoch, otherwise snapshot live.
			refreshAllEpochs(server);
		});
		ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
			// Capture block entities placed during this session into epochs of chunks with no
			// pending owed before the shutdown save persists them; pending-owed chunks keep their
			// frozen epoch. Then mark only ledger-dirty chunks dirty before shutdown removes
			// persistent tickets / unloads chunks; already-unloaded chunks were saved by vanilla.
			refreshAllEpochs(server);
			LEDGER.markDirtyLedgers(server);
			CLOCK.save();
		});
		ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
			CLOCK.clear();
			LEDGER.clear();
			JOURNAL.unload();
			CATCHUP.clear();
			REPORT.onServerStopped();
			DIAG.reset();
		});
		// Note: spawn chunks may load before SERVER_STARTED, so ledger/queue are NOT cleared on start.
		// The clock is loaded on SERVER_STARTED and drain does nothing until CLOCK.isReady().
		ServerChunkEvents.CHUNK_LOAD.register(OfflineProgression::onChunkLoad);
		ServerChunkEvents.CHUNK_UNLOAD.register((world, chunk) -> LEDGER.onChunkUnload(world, chunk.getPos()));
		ServerTickEvents.END_WORLD_TICK.register(CATCHUP::drain);

		// The integrated server can finish its startup catch-up before the player joins; deliver
		// the pending report when the first player connects.
		ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> REPORT.onPlayerJoin(handler.player));

		CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
				OfflineCommand.register(dispatcher));

		LOGGER.info("OfflineProgression PoC initialized");
	}

	private static void onChunkLoad(ServerWorld world, WorldChunk chunk) {
		handleChunkLoad(world, chunk);
	}

	/**
	 * Production chunk-load hook (also callable by the test harness when simulating a reload).
	 * Journal overlays are applied first so the recovered ledger target is validated by the normal
	 * ledger baseline logic before the chunk is queued.
	 */
	public static void handleChunkLoad(ServerWorld world, WorldChunk chunk) {
		ChunkPos pos = chunk.getPos();
		JOURNAL.ensureLoaded(world);
		JOURNAL.recoverChunk(world, chunk);
		LEDGER.onChunkLoad(world, chunk);
		// Epoch snapshot of supported block entities present in the loaded chunk; when catch-up is
		// pending the persisted/frozen epoch is preserved instead of re-snapshotting the live chunk.
		CATCHUP.captureEpoch(world, chunk);
		CATCHUP.enqueue(world, pos);
	}

	private static void applyConfig() {
		REPORT.setEnabled(CONFIG.developerLog());
		REPORT.setDetailsEnabled(CONFIG.developerLogDetails());
	}

	private static void refreshAllEpochs(MinecraftServer server) {
		for (ServerWorld world : server.getWorlds()) {
			CATCHUP.refreshEpochs(world);
		}
	}
}
