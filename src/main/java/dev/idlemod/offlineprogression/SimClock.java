package dev.idlemod.offlineprogression;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.WorldSavePath;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/**
 * Clock-domain time used for offline progression.
 *
 * <pre>
 *   now() = overworld.getTime() + offset
 * </pre>
 *
 * {@code offset} accumulates downtime (and synthetic ticks from /offline simulate).
 * The clock lives inside the world folder so backups/restores of the world stay consistent.
 *
 * On server start:
 * <pre>
 *   realElapsedTicks = max(0, (realNow - lastRealMillis) / 50)
 *   recovered        = max(0, gameTime - lastGameTime)   // ticks already present in gameTime
 *   rawDowntime      = max(0, realElapsedTicks - recovered)
 *   downtime         = min(rawDowntime, config.maxOfflineTicks())
 *   offset          += downtime
 * </pre>
 *
 * The clock file is versioned ({@code "version": 1}). A missing version is an older compatible
 * file (adopted). A corrupt file, a value out of range, or a version newer than supported is
 * handled fail-closed: the clock is reset (offset 0) and no catch-up is paid for that start.
 */
public final class SimClock {
	public static final long TICK_MILLIS = 50L;
	public static final int SCHEMA_VERSION = 1;

	private static final String RELATIVE_PATH = "data/offlineprogression/clock.json";

	private MinecraftServer server;
	private Path file;

	private volatile boolean ready;
	private long offset;
	private long enabledSince;
	private long lastRealMillis;
	private long lastGameTime;
	/** Downtime (ticks) added by the most recent onServerStarted call. */
	private long lastDowntimeTicks;
	/** Real elapsed ticks and already-recovered ticks used to compute lastDowntimeTicks. */
	private long lastRealElapsedTicks;
	private long lastRecoveredTicks;

	public boolean isReady() {
		return ready;
	}

	/** Clock-domain now, or 0 if the clock is not loaded yet. */
	public long now() {
		MinecraftServer s = this.server;
		if (s == null || !ready) {
			return 0L;
		}
		return s.getOverworld().getTime() + offset;
	}

	public long offset() {
		return offset;
	}

	public long enabledSince() {
		return enabledSince;
	}

	public long lastDowntimeTicks() {
		return lastDowntimeTicks;
	}

	public long lastRealElapsedTicks() {
		return lastRealElapsedTicks;
	}

	public long lastRecoveredTicks() {
		return lastRecoveredTicks;
	}

	public Path file() {
		return file;
	}

	/** Called on SERVER_STARTED (before the first END_WORLD_TICK). */
	public synchronized void onServerStarted(MinecraftServer server) {
		this.server = server;
		this.file = server.getSavePath(WorldSavePath.ROOT).resolve(RELATIVE_PATH);

		long gameTime = server.getOverworld().getTime();
		long realNow = System.currentTimeMillis();
		boolean loaded = false;

		if (Files.exists(file)) {
			try {
				String text = Files.readString(file, StandardCharsets.UTF_8);
				JsonElement root = JsonParser.parseString(text);
				if (root == null || !root.isJsonObject()) {
					throw new IllegalArgumentException("clock root is not a JSON object");
				}
				JsonObject o = root.getAsJsonObject();
				if (o.has("version")) {
					long fileVersion = requireLong(o, "version");
					if (fileVersion != SCHEMA_VERSION) {
						throw new IllegalArgumentException("unsupported clock version " + fileVersion);
					}
				}
				long fOffset = requireLong(o, "offset");
				long fEnabledSince = requireLong(o, "enabledSince");
				long fLastReal = requireLong(o, "lastRealMillis");
				long fLastGame = requireLong(o, "lastGameTime");
				if (fOffset < 0L || fEnabledSince < 0L || fLastReal <= 0L || fLastGame < 0L) {
					throw new IllegalArgumentException("clock values out of range");
				}
				if (fOffset > Long.MAX_VALUE - 1_000_000_000_000L) {
					throw new IllegalArgumentException("clock offset out of range");
				}

				long realElapsedTicks = Math.max(0L, (realNow - fLastReal) / TICK_MILLIS);
				long recovered = Math.max(0L, gameTime - fLastGame);
				long rawDowntime = Math.max(0L, realElapsedTicks - recovered);
				long maxTicks = OfflineProgression.CONFIG.maxOfflineTicks();
				long downtime = Math.min(rawDowntime, maxTicks);

				this.offset = fOffset + downtime;
				this.enabledSince = fEnabledSince;
				this.lastRealMillis = realNow;
				this.lastGameTime = gameTime;
				this.lastDowntimeTicks = downtime;
				this.lastRealElapsedTicks = realElapsedTicks;
				this.lastRecoveredTicks = recovered;
				this.ready = true;
				loaded = true;

				OfflineProgression.LOGGER.info(
						"OfflineProgression clock loaded: realElapsedTicks={} recovered={} downtime={} (raw={}, maxOfflineTicks={}) offset={} now={} enabledSince={}",
						realElapsedTicks, recovered, downtime, rawDowntime, maxTicks, offset, now(), enabledSince);
				save();
			} catch (Throwable t) {
				OfflineProgression.LOGGER.error(
						"Clock file {} is unreadable or corrupt; resetting clock and forfeiting catch-up for this start",
						file, t);
			}
		}

		if (!loaded) {
			this.offset = 0L;
			this.enabledSince = gameTime;
			this.lastRealMillis = realNow;
			this.lastGameTime = gameTime;
			this.lastDowntimeTicks = 0L;
			this.lastRealElapsedTicks = 0L;
			this.lastRecoveredTicks = 0L;
			this.ready = true;
			OfflineProgression.LOGGER.info(
					"OfflineProgression clock initialized: gameTime={} enabledSince={} file={}",
					gameTime, enabledSince, file);
			save();
		}
	}

	private static long requireLong(JsonObject o, String key) {
		JsonElement e = o.get(key);
		if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber()) {
			throw new IllegalArgumentException("clock field '" + key + "' is missing or not a number");
		}
		return e.getAsLong();
	}

	/**
	 * Adds synthetic downtime ticks (used by /offline simulate), capped by the configured
	 * maximum offline duration.
	 *
	 * @return the number of ticks actually added
	 */
	public synchronized long addTicks(long ticks) {
		if (!ready || ticks <= 0L) {
			return 0L;
		}
		long cap = OfflineProgression.CONFIG.maxOfflineTicks();
		long applied = Math.min(ticks, cap);
		if (applied <= 0L) {
			return 0L;
		}
		if (offset > Long.MAX_VALUE - applied) {
			OfflineProgression.LOGGER.error("Clock offset overflow; ignoring {} synthetic ticks", applied);
			return 0L;
		}
		this.offset += applied;
		save();
		return applied;
	}

	/** Persists the clock. Safe to call multiple times; atomic replace; never throws. */
	public synchronized void save() {
		MinecraftServer s = this.server;
		Path target = this.file;
		if (!ready || s == null || target == null) {
			return;
		}
		try {
			this.lastRealMillis = System.currentTimeMillis();
			this.lastGameTime = s.getOverworld().getTime();

			String json = "{\n"
					+ "  \"version\": " + SCHEMA_VERSION + ",\n"
					+ "  \"offset\": " + offset + ",\n"
					+ "  \"enabledSince\": " + enabledSince + ",\n"
					+ "  \"lastRealMillis\": " + lastRealMillis + ",\n"
					+ "  \"lastGameTime\": " + lastGameTime + "\n"
					+ "}\n";
			byte[] bytes = json.getBytes(StandardCharsets.UTF_8);

			Path dir = target.getParent();
			Files.createDirectories(dir);
			Path tmp = target.resolveSibling(target.getFileName().toString() + ".tmp");
			try (FileChannel channel = FileChannel.open(tmp,
					StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
				ByteBuffer buf = ByteBuffer.wrap(bytes);
				while (buf.hasRemaining()) {
					channel.write(buf);
				}
				channel.force(true);
			}
			try {
				Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
			} catch (AtomicMoveNotSupportedException e) {
				Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
			}
		} catch (Throwable t) {
			OfflineProgression.LOGGER.error("Failed to save clock file {}", target, t);
		}
	}

	public synchronized void clear() {
		this.server = null;
		this.file = null;
		this.ready = false;
		this.offset = 0L;
		this.enabledSince = 0L;
		this.lastRealMillis = 0L;
		this.lastGameTime = 0L;
		this.lastDowntimeTicks = 0L;
		this.lastRealElapsedTicks = 0L;
		this.lastRecoveredTicks = 0L;
	}
}
