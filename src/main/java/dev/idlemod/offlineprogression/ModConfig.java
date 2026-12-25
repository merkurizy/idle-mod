package dev.idlemod.offlineprogression;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;

/**
 * User-facing configuration, stored in {@code <gameDir>/config/offlineprogression.json}.
 *
 * <p>Settings:
 * <ul>
 *   <li>{@code maxOfflineMinutes}: cap for offline progress (natural downtime and
 *       {@code /offline simulate}), default 1440 (24 hours), valid 0..525600 (0 disables
 *       offline progress).</li>
 *   <li>{@code developerLog}: emit the catch-up summary (chat + server log), default on in
 *       this development build.</li>
 *   <li>{@code developerLogDetails}: include per-chunk detail lines in chat, default on.</li>
 * </ul>
 *
 * <p>Migration / corruption handling is fail-safe: an older file without {@code version} is
 * read with defaults for missing fields; a newer unknown version or a corrupt file logs an
 * error and falls back to the built-in defaults (the corrupt file is kept as {@code .corrupt}
 * for inspection). Saving is atomic (temp file + fsync + move) and never throws.
 */
public final class ModConfig {
	public static final int CURRENT_VERSION = 1;
	public static final long DEFAULT_MAX_OFFLINE_MINUTES = 24L * 60L; // 1440 = 24 hours
	public static final long MAX_OFFLINE_MINUTES = 365L * 24L * 60L; // 525600 = 1 year
	public static final long TICKS_PER_MINUTE = 1200L;
	private static final String FILE_NAME = "offlineprogression.json";

	private Path dir;
	private Path file;
	private int version = CURRENT_VERSION;
	private long maxOfflineMinutes = DEFAULT_MAX_OFFLINE_MINUTES;
	private boolean developerLog = true;
	private boolean developerLogDetails = true;

	public synchronized void load(Path configDir) {
		this.dir = configDir;
		this.file = configDir.resolve(FILE_NAME);
		this.version = CURRENT_VERSION;
		resetDefaults();
		try {
			Files.createDirectories(configDir);
			if (!Files.exists(file)) {
				save();
				return;
			}
			String text = Files.readString(file, StandardCharsets.UTF_8);
			JsonElement root = JsonParser.parseString(text);
			if (root == null || !root.isJsonObject()) {
				throw new IllegalArgumentException("config root is not a JSON object");
			}
			JsonObject o = root.getAsJsonObject();
			int fileVersion = CURRENT_VERSION;
			if (o.has("version")) {
				JsonElement v = o.get("version");
				if (!v.isJsonPrimitive() || !v.getAsJsonPrimitive().isNumber()) {
					throw new IllegalArgumentException("config version is not a number");
				}
				fileVersion = v.getAsInt();
				if (fileVersion > CURRENT_VERSION) {
					OfflineProgression.LOGGER.error(
							"Config {} has unsupported version {} (supported <= {}); using defaults",
							file, fileVersion, CURRENT_VERSION);
					resetDefaults();
					return;
				}
			}
			this.version = fileVersion;
			if (o.has("maxOfflineMinutes")) {
				JsonElement v = o.get("maxOfflineMinutes");
				if (v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber()) {
					this.maxOfflineMinutes = clampMinutes(v.getAsLong());
				} else {
					OfflineProgression.LOGGER.warn("Config {}: maxOfflineMinutes is not a number; using default {}",
							file, DEFAULT_MAX_OFFLINE_MINUTES);
				}
			}
			if (o.has("developerLog")) {
				JsonElement v = o.get("developerLog");
				if (v.isJsonPrimitive() && v.getAsJsonPrimitive().isBoolean()) {
					this.developerLog = v.getAsBoolean();
				} else {
					OfflineProgression.LOGGER.warn("Config {}: developerLog is not a boolean; using default true", file);
				}
			}
			if (o.has("developerLogDetails")) {
				JsonElement v = o.get("developerLogDetails");
				if (v.isJsonPrimitive() && v.getAsJsonPrimitive().isBoolean()) {
					this.developerLogDetails = v.getAsBoolean();
				} else {
					OfflineProgression.LOGGER.warn("Config {}: developerLogDetails is not a boolean; using default true", file);
				}
			}
			// Migrate older version markers silently (the layout is compatible).
			if (fileVersion < CURRENT_VERSION) {
				this.version = CURRENT_VERSION;
				save();
			}
		} catch (Throwable t) {
			OfflineProgression.LOGGER.error(
					"Config {} is unreadable or corrupt; using defaults (corrupt copy kept as .corrupt)", file, t);
			backupCorrupt();
			resetDefaults();
			save();
		}
	}

	private void resetDefaults() {
		this.maxOfflineMinutes = DEFAULT_MAX_OFFLINE_MINUTES;
		this.developerLog = true;
		this.developerLogDetails = true;
	}

	private void backupCorrupt() {
		try {
			if (file != null && Files.exists(file)) {
				Files.copy(file, file.resolveSibling(FILE_NAME + ".corrupt"), StandardCopyOption.REPLACE_EXISTING);
			}
		} catch (Throwable ignored) {
			// best effort only
		}
	}

	public static long clampMinutes(long minutes) {
		return Math.max(0L, Math.min(MAX_OFFLINE_MINUTES, minutes));
	}

	public synchronized long maxOfflineMinutes() {
		return maxOfflineMinutes;
	}

	public synchronized long maxOfflineTicks() {
		return maxOfflineMinutes * TICKS_PER_MINUTE;
	}

	public synchronized void setMaxOfflineMinutes(long minutes) {
		this.maxOfflineMinutes = clampMinutes(minutes);
	}

	public synchronized boolean developerLog() {
		return developerLog;
	}

	public synchronized void setDeveloperLog(boolean enabled) {
		this.developerLog = enabled;
	}

	public synchronized boolean developerLogDetails() {
		return developerLogDetails;
	}

	public synchronized void setDeveloperLogDetails(boolean enabled) {
		this.developerLogDetails = enabled;
	}

	public synchronized Path file() {
		return file;
	}

	/** Persists the configuration. Atomic replace; never throws. */
	public synchronized void save() {
		Path target = this.file;
		if (target == null) {
			return;
		}
		try {
			String json = "{\n"
					+ "  \"version\": " + CURRENT_VERSION + ",\n"
					+ "  \"maxOfflineMinutes\": " + maxOfflineMinutes + ",\n"
					+ "  \"developerLog\": " + developerLog + ",\n"
					+ "  \"developerLogDetails\": " + developerLogDetails + "\n"
					+ "}\n";
			byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
			Path parent = target.getParent();
			if (parent != null) {
				Files.createDirectories(parent);
			}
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
			OfflineProgression.LOGGER.error("Failed to save config file {}", target, t);
		}
	}
}
