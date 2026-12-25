package dev.idlemod.offlineprogression;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.context.CommandContext;
import net.minecraft.registry.RegistryKey;
import net.minecraft.server.command.CommandManager;
import net.minecraft.server.command.ServerCommandSource;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.World;

/**
 * Commands:
 *   /offline status
 *   /offline simulate <minutes>   (adds up to minutes * 1200 ticks of synthetic downtime, capped)
 *   /offline catchup              (enqueues loaded chunks and drains immediately with a large budget)
 *   /offline config               (show user config)
 *   /offline maxoffline <minutes> (set maximum offline duration; 0 disables offline progress)
 *   /offline devlog [on|off]      (developer catch-up report)
 *   /offline devlog details [on|off]
 */
public final class OfflineCommand {
	private static final long CATCHUP_DEADLINE_NANOS = 50_000_000L; // 50 ms for the manual command
	private static final long CATCHUP_TICK_BUDGET = 50_000_000L;

	private OfflineCommand() {
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	public static void register(CommandDispatcher<ServerCommandSource> dispatcher) {
		dispatcher.register(CommandManager.literal("offline")
				.then(CommandManager.literal("status").executes(OfflineCommand::status))
				.then(CommandManager.literal("simulate")
						.then(CommandManager.argument("minutes", LongArgumentType.longArg(1L, 525_600L))
								.executes(OfflineCommand::simulate)))
				.then(CommandManager.literal("catchup").executes(OfflineCommand::catchup))
				.then(CommandManager.literal("config").executes(OfflineCommand::configStatus))
				.then(CommandManager.literal("maxoffline")
						.executes(OfflineCommand::maxOfflineStatus)
						.then(CommandManager.argument("minutes", LongArgumentType.longArg(0L, ModConfig.MAX_OFFLINE_MINUTES))
								.executes(OfflineCommand::setMaxOffline)))
				.then(CommandManager.literal("devlog")
						.executes(OfflineCommand::devlogStatus)
						.then(CommandManager.literal("on").executes(ctx -> setDevlog(ctx, true)))
						.then(CommandManager.literal("off").executes(ctx -> setDevlog(ctx, false)))
						.then(CommandManager.literal("details")
								.executes(OfflineCommand::devlogDetailsStatus)
								.then(CommandManager.literal("on").executes(ctx -> setDevlogDetails(ctx, true)))
								.then(CommandManager.literal("off").executes(ctx -> setDevlogDetails(ctx, false))))));
	}

	private static int status(CommandContext<ServerCommandSource> ctx) {
		ServerCommandSource src = ctx.getSource();
		SimClock clock = OfflineProgression.CLOCK;
		Diagnostics d = OfflineProgression.DIAG;
		ChunkLedger ledger = OfflineProgression.LEDGER;
		CatchupService catchup = OfflineProgression.CATCHUP;

		StringBuilder sb = new StringBuilder();
		sb.append("OfflineProgression status");
		sb.append(" | clock ready=").append(clock.isReady())
				.append(" now=").append(clock.now())
				.append(" offset=").append(clock.offset())
				.append(" enabledSince=").append(clock.enabledSince())
				.append(" gameTime=").append(src.getServer().getOverworld().getTime());

		for (ServerWorld w : src.getServer().getWorlds()) {
			RegistryKey<World> key = w.getRegistryKey();
			sb.append(" | ").append(key.getValue())
					.append(" active=").append(ledger.activeCount(key))
					.append(" tracked=").append(ledger.entryCount(key))
					.append(" queued=").append(catchup.queuedCount(key))
					.append(" loadedChunks=").append(w.getChunkManager().getTotalChunksLoadedCount());
		}

		if (src.getPlayer() != null) {
			ServerWorld w = src.getWorld();
			ChunkPos cp = src.getPlayer().getChunkPos();
			ChunkLedger.Entry e = ledger.get(w.getRegistryKey(), cp);
			long stamp = e == null ? 0L : e.stamp();
			long offsetSeen = e == null ? -1L : e.offsetSeen();
			long debt = (e != null && clock.isReady()) ? Math.max(0L, clock.now() - stamp) : 0L;
			long owed = (e != null && clock.isReady() && offsetSeen >= 0L)
					? Math.max(0L, clock.offset() - offsetSeen) : 0L;
			sb.append(" | playerChunk=").append(cp.x).append(',').append(cp.z)
					.append(" stamp=").append(stamp)
					.append(" offsetSeen=").append(offsetSeen)
					.append(" debt=").append(debt)
					.append(" owed=").append(owed)
					.append(" queued=").append(e != null && e.queued())
					.append(" blockTicking=").append(w.shouldTickBlocksInChunk(cp.toLong()));
		}

		sb.append(" | diag stampsRead=").append(d.stampsRead.get())
				.append(" stampsWritten=").append(d.stampsWritten.get())
				.append(" stampsMissing=").append(d.stampsMissing.get())
				.append(" ledgerLegacyReads=").append(d.ledgerLegacyReads.get())
				.append(" ledgerCorruptReads=").append(d.ledgerCorruptReads.get())
				.append(" ledgerDirtyMarks=").append(d.ledgerDirtyMarks.get())
				.append(" liveTicks=").append(d.liveTicks.get())
				.append(" paidTicks=").append(d.paidTicks.get())
				.append(" fastForwardedTicks=").append(d.fastForwardedTicks.get())
				.append(" forfeitedTicks=").append(d.forfeitedTicks.get())
				.append(" unhandledChunks=").append(d.unhandledChunks.get())
				.append(" rejectedChunks=").append(d.rejectedChunks.get())
				.append(" handlerErrors=").append(d.handlerErrors.get())
				.append(" enqueuedChunks=").append(d.enqueuedChunks.get())
				.append(" drains=").append(d.drainCalls.get())
				.append(" drainMsTotal=").append(String.format(java.util.Locale.ROOT, "%.1f", d.drainNanosTotal.get() / 1_000_000.0))
				.append(" drainMsWorst=").append(String.format(java.util.Locale.ROOT, "%.2f", d.drainNanosWorst.get() / 1_000_000.0));

		String line = sb.toString();
		src.sendFeedback(() -> Text.literal(line), false);
		return 1;
	}

	private static int simulate(CommandContext<ServerCommandSource> ctx) {
		ServerCommandSource src = ctx.getSource();
		long minutes = LongArgumentType.getLong(ctx, "minutes");
		long requested = minutes * 1200L;

		// Refresh per-chunk BE epochs from the current loaded world BEFORE the synthetic downtime is
		// added: block entities already placed are eligible, block entities placed afterwards are not.
		for (ServerWorld w : src.getServer().getWorlds()) {
			OfflineProgression.CATCHUP.refreshEpochs(w);
		}
		long ticks = OfflineProgression.CLOCK.addTicks(requested);
		OfflineProgression.REPORT.onSyntheticDowntime(ticks);

		int active = 0;
		for (ServerWorld w : src.getServer().getWorlds()) {
			OfflineProgression.CATCHUP.enqueueLoaded(w);
			active += OfflineProgression.LEDGER.activeCount(w.getRegistryKey());
		}

		long now = OfflineProgression.CLOCK.now();
		int queued = active;
		long applied = ticks;
		String capNote = applied < requested
				? " (requested " + requested + ", capped by maxOfflineMinutes="
						+ OfflineProgression.CONFIG.maxOfflineMinutes() + ")"
				: "";
		src.sendFeedback(() -> Text.literal("OfflineProgression: added " + applied
				+ " ticks of simulated downtime" + capNote + " (now=" + now + "); queued catch-up for "
				+ queued + " loaded chunk(s)."), true);
		return 1;
	}

	private static int configStatus(CommandContext<ServerCommandSource> ctx) {
		ModConfig cfg = OfflineProgression.CONFIG;
		ctx.getSource().sendFeedback(() -> Text.literal(
				"OfflineProgression config: maxOfflineMinutes=" + cfg.maxOfflineMinutes()
						+ " (maxOfflineTicks=" + cfg.maxOfflineTicks()
						+ "), developerLog=" + (cfg.developerLog() ? "on" : "off")
						+ ", developerLogDetails=" + (cfg.developerLogDetails() ? "on" : "off")
						+ " | file=" + cfg.file()), false);
		return 1;
	}

	private static int maxOfflineStatus(CommandContext<ServerCommandSource> ctx) {
		ModConfig cfg = OfflineProgression.CONFIG;
		ctx.getSource().sendFeedback(() -> Text.literal(
				"OfflineProgression maxOfflineMinutes=" + cfg.maxOfflineMinutes()
						+ " (" + cfg.maxOfflineTicks() + " ticks)"), false);
		return 1;
	}

	private static int setMaxOffline(CommandContext<ServerCommandSource> ctx) {
		long minutes = LongArgumentType.getLong(ctx, "minutes");
		ModConfig cfg = OfflineProgression.CONFIG;
		cfg.setMaxOfflineMinutes(minutes);
		cfg.save();
		ctx.getSource().sendFeedback(() -> Text.literal(
				"OfflineProgression maxOfflineMinutes set to " + cfg.maxOfflineMinutes()
						+ " (" + cfg.maxOfflineTicks()
						+ " ticks); applies to new downtime and /offline simulate immediately"), true);
		return 1;
	}

	private static int catchup(CommandContext<ServerCommandSource> ctx) {
		ServerCommandSource src = ctx.getSource();
		long total = 0L;
		for (ServerWorld w : src.getServer().getWorlds()) {
			OfflineProgression.CATCHUP.enqueueLoaded(w);
			total += OfflineProgression.CATCHUP.drain(w, CATCHUP_TICK_BUDGET, CATCHUP_DEADLINE_NANOS);
		}
		OfflineProgression.REPORT.flush(src.getServer(), false);
		long replayed = total;
		src.sendFeedback(() -> Text.literal("OfflineProgression: replayed " + replayed + " tick(s)."), true);
		return 1;
	}

	private static int devlogStatus(CommandContext<ServerCommandSource> ctx) {
		boolean on = OfflineProgression.REPORT.isEnabled();
		boolean details = OfflineProgression.REPORT.isDetailsEnabled();
		ctx.getSource().sendFeedback(() -> Text.literal(
				"OfflineProgression developer log is " + (on ? "on" : "off")
						+ " (per-chunk details: " + (details ? "on" : "off") + ")"), false);
		return 1;
	}

	private static int setDevlog(CommandContext<ServerCommandSource> ctx, boolean on) {
		OfflineProgression.REPORT.setEnabled(on);
		OfflineProgression.CONFIG.setDeveloperLog(on);
		OfflineProgression.CONFIG.save();
		ctx.getSource().sendFeedback(() -> Text.literal(
				"OfflineProgression developer log " + (on ? "enabled" : "disabled")), true);
		return 1;
	}

	private static int devlogDetailsStatus(CommandContext<ServerCommandSource> ctx) {
		boolean details = OfflineProgression.REPORT.isDetailsEnabled();
		ctx.getSource().sendFeedback(() -> Text.literal(
				"OfflineProgression developer log per-chunk details are " + (details ? "on" : "off")), false);
		return 1;
	}

	private static int setDevlogDetails(CommandContext<ServerCommandSource> ctx, boolean details) {
		OfflineProgression.REPORT.setDetailsEnabled(details);
		OfflineProgression.CONFIG.setDeveloperLogDetails(details);
		OfflineProgression.CONFIG.save();
		ctx.getSource().sendFeedback(() -> Text.literal(
				"OfflineProgression developer log per-chunk details " + (details ? "enabled" : "disabled")), true);
		return 1;
	}
}
