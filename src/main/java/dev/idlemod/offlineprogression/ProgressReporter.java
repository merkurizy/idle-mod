package dev.idlemod.offlineprogression;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Developer-facing catch-up report.
 *
 * <p>Accumulates one report episode across drain calls (a catch-up run can span many world ticks)
 * and emits a short chat summary followed by per-chunk details when the run finishes or stalls.
 * The developer log is enabled by default in this development build and can be toggled with
 * {@code /offline devlog on|off}; per-chunk chat details can be toggled separately with
 * {@code /offline devlog details on|off}.
 *
 * <p>Chat lines are sent to online players. If no player is online yet (integrated server start),
 * the lines are kept and sent to the first player that joins. The summary is also written to the
 * server log at INFO level and the full detail lines at DEBUG level so headless runs leave a trace
 * even when chat details are turned off.
 */
public final class ProgressReporter {
	private static final int MAX_DETAIL_CHUNKS = 12;
	private static final int MAX_DETAIL_BES_PER_CHUNK = 8;
	private static final int MAX_PENDING_LINES = 240;
	private static final long EPISODE_TIMEOUT_TICKS = 200L; // 10 s of game time
	private static final long STARTUP_GRACE_TICKS = 100L; // 5 s before reporting an idle startup

	private volatile boolean enabled = true;
	private volatile boolean details = true;
	private final Deque<Text> pending = new ArrayDeque<>();
	private Episode episode;
	private MinecraftServer server;

	/** One block entity that was considered while replaying a chunk. */
	public record BeEvent(BlockPos pos, String type, String handler, String action, long ticks, String reason) {
	}

	/** Mutable per-chunk accumulator filled by CatchupService while it replays one chunk. */
	public static final class ChunkRecord {
		final ChunkPos pos;
		final long owed;
		final long startedNanos = System.nanoTime();
		final List<BeEvent> blockEntities = new ArrayList<>();
		final Map<String, Long> handlerTicks = new LinkedHashMap<>();
		long paid;
		long fastForwarded;
		long forfeited;
		long nanos;
		String outcome = "unknown";
		String reason;
		int eventCount;
		boolean eventsTruncated;

		ChunkRecord(ChunkPos pos, long owed) {
			this.pos = pos;
			this.owed = owed;
		}

		public void addBe(BlockPos pos, String type, String handler, String action, long ticks, String reason) {
			eventCount++;
			if (blockEntities.size() < MAX_DETAIL_BES_PER_CHUNK) {
				blockEntities.add(new BeEvent(pos, type, handler, action, ticks, reason));
			} else {
				eventsTruncated = true;
			}
		}

		public void addHandlerTicks(String handler, long ticks) {
			if (handler != null && ticks > 0L) {
				handlerTicks.merge(handler, ticks, Long::sum);
			}
		}

		void finish(long nanos) {
			this.nanos = nanos;
		}
	}

	private static final class Episode {
		final long startedGameTime;
		final long startupOfflineTicks;
		final long startupRealElapsedTicks;
		final long startupRecoveredTicks;
		final List<ChunkRecord> chunks = new ArrayList<>();
		final Map<String, Long> handlerTicks = new LinkedHashMap<>();
		long syntheticTicks;
		long paid;
		long fastForwarded;
		long forfeited;
		long owed;
		long totalNanos;
		int chunksRecorded;
		int chunksPaid;
		int chunksQuiescent;
		int chunksRejected;
		int chunksForfeited;
		int chunksError;
		boolean detailsTruncated;

		Episode(long startedGameTime, long startupOfflineTicks, long startupRealElapsedTicks,
				long startupRecoveredTicks) {
			this.startedGameTime = startedGameTime;
			this.startupOfflineTicks = startupOfflineTicks;
			this.startupRealElapsedTicks = startupRealElapsedTicks;
			this.startupRecoveredTicks = startupRecoveredTicks;
		}
	}

	public boolean isEnabled() {
		return enabled;
	}

	public void setEnabled(boolean enabled) {
		this.enabled = enabled;
		if (!enabled) {
			pending.clear();
			episode = null;
		}
	}

	public boolean isDetailsEnabled() {
		return details;
	}

	public void setDetailsEnabled(boolean details) {
		this.details = details;
	}

	public void onServerStarted(MinecraftServer server) {
		this.server = server;
		this.pending.clear();
		this.episode = new Episode(server.getOverworld().getTime(), OfflineProgression.CLOCK.lastDowntimeTicks(),
				OfflineProgression.CLOCK.lastRealElapsedTicks(), OfflineProgression.CLOCK.lastRecoveredTicks());
	}

	public void onServerStopped() {
		this.server = null;
		this.pending.clear();
		this.episode = null;
	}

	/** Records synthetic downtime added by /offline simulate. */
	public void onSyntheticDowntime(long ticks) {
		if (!enabled || ticks <= 0L) {
			return;
		}
		ensureEpisode();
		episode.syntheticTicks += ticks;
	}

	public ChunkRecord newChunkRecord(ChunkPos pos, long owed) {
		return new ChunkRecord(pos, owed);
	}

	public void recordChunk(ChunkRecord rec) {
		if (!enabled || rec == null) {
			return;
		}
		ensureEpisode();
		Episode ep = episode;
		ep.chunksRecorded++;
		ep.owed += rec.owed;
		ep.paid += rec.paid;
		ep.fastForwarded += rec.fastForwarded;
		ep.forfeited += rec.forfeited;
		ep.totalNanos += rec.nanos;
		for (Map.Entry<String, Long> e : rec.handlerTicks.entrySet()) {
			ep.handlerTicks.merge(e.getKey(), e.getValue(), Long::sum);
		}
		switch (rec.outcome) {
			case "paid" -> ep.chunksPaid++;
			case "quiescent" -> ep.chunksQuiescent++;
			case "rejected" -> ep.chunksRejected++;
			case "error" -> ep.chunksError++;
			default -> ep.chunksForfeited++;
		}
		if (ep.chunks.size() < MAX_DETAIL_CHUNKS) {
			ep.chunks.add(rec);
		} else {
			ep.detailsTruncated = true;
		}
	}

	/**
	 * Called after each drain. Flushes when the run is idle, when no productive work happened
	 * (stalled on unready chunks), or after the episode timeout; keeps accumulating while a
	 * productive catch-up is still in progress.
	 */
	public void onDrainEnd(MinecraftServer server, boolean productive, boolean allIdle, long gameTime) {
		if (!enabled || episode == null) {
			return;
		}
		Episode ep = episode;
		long age = gameTime - ep.startedGameTime;
		boolean hasData = ep.chunksRecorded > 0;
		boolean hasOffline = ep.startupOfflineTicks > 0L || ep.syntheticTicks > 0L;
		if (hasData && (allIdle || !productive || age >= EPISODE_TIMEOUT_TICKS)) {
			flush(server, false);
			return;
		}
		if (!hasData && hasOffline && age >= STARTUP_GRACE_TICKS) {
			flush(server, false);
			return;
		}
		if (!hasData && !hasOffline && age >= EPISODE_TIMEOUT_TICKS) {
			// Nothing to report (no debt and no processing): drop the empty episode.
			episode = null;
		}
	}

	public void flush(MinecraftServer server, boolean force) {
		if (!enabled || episode == null) {
			return;
		}
		Episode ep = episode;
		boolean hasData = ep.chunksRecorded > 0;
		boolean hasOffline = ep.startupOfflineTicks > 0L || ep.syntheticTicks > 0L;
		if (!force && !hasData && !hasOffline) {
			episode = null;
			return;
		}
		List<Text> summary = buildSummaryLines(server, ep);
		List<Text> detailLines = buildDetailLines(ep);
		episode = null;

		List<Text> chat = new ArrayList<>(summary.size() + detailLines.size());
		chat.addAll(summary);
		if (details) {
			chat.addAll(detailLines);
		}

		MinecraftServer target = server != null ? server : this.server;
		if (target != null && !target.getPlayerManager().getPlayerList().isEmpty()) {
			for (Text line : chat) {
				target.getPlayerManager().broadcast(line, false);
			}
		} else {
			for (Text line : chat) {
				pending.addLast(line);
			}
			while (pending.size() > MAX_PENDING_LINES) {
				pending.removeFirst();
			}
		}
		for (Text line : summary) {
			OfflineProgression.LOGGER.info("{}", line.getString());
		}
		for (Text line : detailLines) {
			OfflineProgression.LOGGER.debug("{}", line.getString());
		}
	}

	public void onPlayerJoin(ServerPlayerEntity player) {
		if (!enabled || pending.isEmpty()) {
			return;
		}
		while (!pending.isEmpty()) {
			player.sendMessage(pending.removeFirst(), false);
		}
	}

	private void ensureEpisode() {
		if (episode != null || !enabled) {
			return;
		}
		MinecraftServer s = this.server;
		long gameTime = s != null ? s.getOverworld().getTime() : 0L;
		episode = new Episode(gameTime, 0L, 0L, 0L);
	}

	private List<Text> buildSummaryLines(MinecraftServer server, Episode ep) {
		List<Text> lines = new ArrayList<>();
		long offlineTicks = ep.startupOfflineTicks + ep.syntheticTicks;
		if (offlineTicks > 0L || ep.startupRealElapsedTicks > 0L) {
			lines.add(Text.literal("[OfflineProgression] Offline time: " + formatDuration(offlineTicks)
					+ " (" + offlineTicks + " credited ticks; real=" + ep.startupRealElapsedTicks
					+ " ticks, recovered=" + ep.startupRecoveredTicks
					+ ", synthetic=" + ep.syntheticTicks + " ticks)"));
		} else {
			lines.add(Text.literal("[OfflineProgression] Catch-up summary (manual or pending debt)"));
		}

		long processed = ep.paid + ep.fastForwarded + ep.forfeited;
		lines.add(Text.literal("[OfflineProgression] owed=" + ep.owed + " ticks, processed=" + processed
				+ " (paid=" + ep.paid + ", fast-forwarded=" + ep.fastForwarded
				+ ", forfeited=" + ep.forfeited + ")"));

		String handlers = ep.handlerTicks.isEmpty() ? "none" : joinCounts(ep.handlerTicks);
		lines.add(Text.literal("[OfflineProgression] chunks=" + ep.chunksRecorded
				+ " (paid=" + ep.chunksPaid + ", quiescent=" + ep.chunksQuiescent
				+ ", rejected=" + ep.chunksRejected + ", forfeited=" + ep.chunksForfeited
				+ ", errors=" + ep.chunksError
				+ "), handlers: " + handlers));

		long[] remaining = remainingDebt(server);
		lines.add(Text.literal("[OfflineProgression] elapsed=" + formatMillis(ep.totalNanos)
				+ " ms, remaining debt=" + remaining[0] + " ticks in " + remaining[1] + " chunk(s)"));
		return lines;
	}

	private List<Text> buildDetailLines(Episode ep) {
		List<Text> lines = new ArrayList<>();
		if (ep.chunks.isEmpty()) {
			return lines;
		}
		lines.add(Text.literal("[OfflineProgression] per-chunk details:"));
		for (ChunkRecord rec : ep.chunks) {
			lines.add(Text.literal("[OfflineProgression]   chunk " + rec.pos.x + "," + rec.pos.z
					+ ": " + rec.outcome + " owed=" + rec.owed + " paid=" + rec.paid
					+ " ff=" + rec.fastForwarded + " forfeit=" + rec.forfeited
					+ " " + formatMillis(rec.nanos) + "ms"
					+ (rec.reason != null ? " (" + rec.reason + ")" : "")));
			int shown = 0;
			for (BeEvent ev : rec.blockEntities) {
				lines.add(Text.literal("[OfflineProgression]     " + ev.type() + "@" + posString(ev.pos())
						+ (ev.handler() != null ? " handler=" + ev.handler() : "")
						+ " " + ev.action()
						+ (ev.ticks() > 0L ? " " + ev.ticks() + "t" : "")
						+ (ev.reason() != null ? " (" + ev.reason() + ")" : "")));
				shown++;
			}
			if (rec.eventsTruncated) {
				lines.add(Text.literal("[OfflineProgression]     ... "
						+ (rec.eventCount - shown) + " more block entity event(s)"));
			}
		}
		if (ep.detailsTruncated) {
			lines.add(Text.literal("[OfflineProgression]   ... more chunk details omitted (see server log at DEBUG)"));
		}
		return lines;
	}

	private static long[] remainingDebt(MinecraftServer server) {
		if (server == null) {
			return new long[]{0L, 0L};
		}
		long offset = OfflineProgression.CLOCK.offset();
		long ticks = 0L;
		int chunks = 0;
		for (ServerWorld world : server.getWorlds()) {
			ChunkLedger.WorldLedger wl = OfflineProgression.LEDGER.worldLedger(world.getRegistryKey());
			if (wl == null) {
				continue;
			}
			for (ChunkLedger.Entry e : wl.entries.values()) {
				long seen = e.offsetSeen();
				if (seen >= 0L && seen < offset) {
					ticks += offset - seen;
					chunks++;
				}
			}
		}
		return new long[]{ticks, chunks};
	}

	private static String joinCounts(Map<String, Long> counts) {
		StringBuilder sb = new StringBuilder();
		for (Map.Entry<String, Long> e : counts.entrySet()) {
			if (sb.length() > 0) {
				sb.append(", ");
			}
			sb.append(e.getKey()).append('=').append(e.getValue());
		}
		return sb.toString();
	}

	private static String formatDuration(long ticks) {
		long totalSeconds = ticks * SimClock.TICK_MILLIS / 1000L;
		long days = totalSeconds / 86400L;
		long hours = (totalSeconds % 86400L) / 3600L;
		long minutes = (totalSeconds % 3600L) / 60L;
		long seconds = totalSeconds % 60L;
		StringBuilder sb = new StringBuilder();
		if (days > 0L) {
			sb.append(days).append("d ");
		}
		if (days > 0L || hours > 0L) {
			sb.append(hours).append("h ");
		}
		if (days > 0L || hours > 0L || minutes > 0L) {
			sb.append(minutes).append("m ");
		}
		sb.append(seconds).append('s');
		return sb.toString();
	}

	private static String formatMillis(long nanos) {
		return String.format(Locale.ROOT, "%.1f", nanos / 1_000_000.0);
	}

	private static String posString(BlockPos pos) {
		return pos.getX() + "," + pos.getY() + "," + pos.getZ();
	}
}
