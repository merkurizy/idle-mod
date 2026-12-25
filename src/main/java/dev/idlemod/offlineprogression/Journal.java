package dev.idlemod.offlineprogression;

import dev.idlemod.offlineprogression.mixin.AbstractFurnaceBlockEntityAccessor;
import dev.idlemod.offlineprogression.mixin.BrewingStandBlockEntityAccessor;
import dev.idlemod.offlineprogression.mixin.HopperBlockEntityAccessor;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.BrewingStandBlockEntity;
import net.minecraft.block.entity.HopperBlockEntity;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtElement;
import net.minecraft.nbt.NbtHelper;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtList;
import net.minecraft.registry.Registries;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Identifier;
import net.minecraft.util.WorldSavePath;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.WorldChunk;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.CRC32;

/**
 * Durable write-ahead journal for cross-chunk replay transactions.
 *
 * <p>Every replay batch that spans more than one chunk is wrapped in a transaction:
 * <ol>
 *   <li>INTENT (with the exact before-state of every participating chunk and component block
 *       entity) is appended and fsynced before any inventory is modified;</li>
 *   <li>the vanilla ticks are applied in memory;</li>
 *   <li>COMPLETE (with the exact after-state and target ledger values) is appended and fsynced
 *       before the corresponding chunk ledgers are advanced;</li>
 *   <li>each participating chunk is acknowledged once its chunk NBT was serialized with the
 *       applied state; the transaction is retired when all participating chunks are acknowledged.</li>
 * </ol>
 *
 * <p>Recovery is lazy per loaded chunk and never forces a chunk load: when a chunk loads, every
 * unacknowledged journal transaction touching it is re-applied in transaction order (COMPLETE
 * transactions roll forward to the after-state, INTENT-only transactions roll back to the
 * before-state). Applying a snapshot is an exact overwrite, so repeating recovery is idempotent;
 * a chunk which already acknowledged a transaction in its saved NBT is not overlaid again.
 *
 * <p>The journal file is append-only with a magic/version header, length-prefixed NBT records and
 * a CRC32 per record. Any malformed, truncated or inconsistent journal data marks the journal
 * unhealthy: no replay or recovery is attempted and the file is left untouched (fail closed).
 */
public final class Journal {
	public enum Stage {
		AFTER_INTENT_WRITE,
		AFTER_TICKS_BEFORE_COMPLETE,
		AFTER_COMPLETE_BEFORE_PROGRESS,
		AFTER_PROGRESS_BEFORE_ACK_REGISTER,
		AFTER_ACK_WRITE,
		BEFORE_RETIRE
	}

	public interface Hook {
		void on(Stage stage, long txId);
	}

	/** Test-only simulated crash signal; never thrown in normal operation. */
	public static final class CrashSimulationException extends RuntimeException {
		public CrashSimulationException(String message) {
			super(message);
		}
	}

	public record NodeSnapshot(long pos, NbtCompound state, NbtCompound be) {
	}

	public record ChunkSnapshot(int x, int z, long stamp, long offsetSeen, List<NodeSnapshot> nodes) {
		long packed() {
			return ChunkPos.toLong(x, z);
		}
	}

	public record Snapshot(List<ChunkSnapshot> chunks) {
	}

	private static final class Tx {
		final long id;
		final String world;
		final Snapshot before;
		Snapshot after;
		boolean complete;
		/** Chunks whose persisted chunk NBT marker proved this transaction's state is durable. */
		final Set<Long> acked = new HashSet<>();
		final Map<Long, ChunkSnapshot> beforeByChunk = new LinkedHashMap<>();
		final Map<Long, ChunkSnapshot> afterByChunk = new LinkedHashMap<>();

		Tx(long id, String world, Snapshot before) {
			this.id = id;
			this.world = world;
			this.before = before;
			for (ChunkSnapshot c : before.chunks()) {
				beforeByChunk.put(c.packed(), c);
			}
		}

		void setAfter(Snapshot after) {
			this.after = after;
			this.complete = true;
			afterByChunk.clear();
			for (ChunkSnapshot c : after.chunks()) {
				afterByChunk.put(c.packed(), c);
			}
		}
	}

	private static final int RECORD_MAGIC = 0x4F504A32; // "OPJ2"
	private static final int HEADER_MAGIC = 0x4F504A31; // "OPJ1"
	private static final int FILE_VERSION = 3;
	private static final int HEADER_BYTES = 24;
	private static final int TYPE_INTENT = 1;
	private static final int TYPE_COMPLETE = 2;
	private static final int TYPE_ACK = 3;
	private static final int TYPE_RETIRE = 4;
	private static final int MAX_PAYLOAD_BYTES = 32 * 1024 * 1024;
	private static final int MAX_RECORD_BYTES = 256 * 1024 * 1024;
	private static final String FILE_NAME = "offlineprogression-journal.bin";
	private static final int COMPACT_DEAD_RECORDS = 64;

	private volatile Hook hook;
	private Path path;
	private boolean loaded;
	private boolean healthy = true;
	private String unhealthyReason;
	private long journalId;
	private long nextTxId = 1L;
	private int deadRecords;
	private final Map<Long, Tx> txs = new LinkedHashMap<>();
	/** Chunk key -> transaction ids whose target state is present in the live chunk. */
	private final Map<String, LinkedHashSet<Long>> appliedByChunk = new HashMap<>();

	public void setHook(Hook hook) {
		this.hook = hook;
	}

	public void fire(Stage stage, long txId) {
		Hook h = this.hook;
		if (h != null) {
			h.on(stage, txId);
		}
	}

	public synchronized boolean isHealthy() {
		return healthy;
	}

	public synchronized String unhealthyReason() {
		return unhealthyReason;
	}

	public synchronized boolean isLoaded() {
		return loaded;
	}

	public synchronized Path file() {
		return path;
	}

	public synchronized int pendingTxCount() {
		return txs.size();
	}

	public synchronized long nextTxIdForTests() {
		return nextTxId;
	}

	/** Drops all in-memory session state; the journal file is left untouched. */
	public synchronized void unload() {
		loaded = false;
		healthy = true;
		unhealthyReason = null;
		journalId = 0L;
		nextTxId = 1L;
		deadRecords = 0;
		txs.clear();
		appliedByChunk.clear();
	}

	public synchronized long journalId() {
		return journalId;
	}

	private static long randomJournalId() {
		long id;
		do {
			id = java.util.concurrent.ThreadLocalRandom.current().nextLong();
		} while (id == 0L);
		return id;
	}

	/** Loads the journal for the server that owns {@code world} if not loaded yet. */
	public synchronized void ensureLoaded(ServerWorld world) {
		MinecraftServer server = world.getServer();
		if (server == null) {
			return;
		}
		Path p = server.getSavePath(WorldSavePath.ROOT).resolve(FILE_NAME);
		if (loaded && p.equals(path)) {
			return;
		}
		unload();
		path = p;
		loaded = true;
		loadFromDisk();
	}

	/** Marks the journal unhealthy (fail closed) and logs the reason once. */
	public synchronized void fail(String reason, Throwable t) {
		if (!healthy) {
			return;
		}
		healthy = false;
		unhealthyReason = reason;
		if (t != null) {
			OfflineProgression.LOGGER.error("OfflineProgression journal failed closed: {} (file {})", reason, path, t);
		} else {
			OfflineProgression.LOGGER.error("OfflineProgression journal failed closed: {} (file {})", reason, path);
		}
	}

	public synchronized void failClosedFromLoad(String reason) {
		healthy = false;
		unhealthyReason = reason;
		txs.clear();
		appliedByChunk.clear();
		OfflineProgression.LOGGER.error("OfflineProgression journal is corrupt/incomplete ({}); replay disabled, file {} left untouched",
				reason, path);
	}

	// ------------------------------------------------------------------ disk format

	private void loadFromDisk() {
		healthy = true;
		unhealthyReason = null;
		txs.clear();
		appliedByChunk.clear();
		nextTxId = 1L;
		deadRecords = 0;
		journalId = randomJournalId();
		if (path == null || !Files.exists(path)) {
			return;
		}
		try {
			byte[] data = Files.readAllBytes(path);
			if (data.length == 0) {
				failClosedFromLoad("empty journal file");
				return;
			}
			int pos = 0;
			if (data.length < HEADER_BYTES) {
				failClosedFromLoad("truncated header");
				return;
			}
			int headerMagic = readInt(data, pos);
			int version = readInt(data, pos + 4);
			long fileJournalId = readLong(data, pos + 8);
			long headerNextTxId = readLong(data, pos + 16);
			pos += HEADER_BYTES;
			if (headerMagic != HEADER_MAGIC || version != FILE_VERSION || fileJournalId == 0L
					|| headerNextTxId <= 0L) {
				failClosedFromLoad("bad header magic/version/high-water");
				return;
			}
			journalId = fileJournalId;
			nextTxId = headerNextTxId;
			Set<Long> seenIds = new HashSet<>();
			while (pos < data.length) {
				if (data.length - pos < 16) {
					failClosedFromLoad("truncated record header at offset " + pos);
					return;
				}
				int magic = readInt(data, pos);
				int type = readInt(data, pos + 4);
				int len = readInt(data, pos + 8);
				int crc = readInt(data, pos + 12);
				pos += 16;
				if (magic != RECORD_MAGIC) {
					failClosedFromLoad("bad record magic at offset " + (pos - 16));
					return;
				}
				if (len < 0 || len > MAX_PAYLOAD_BYTES || len > data.length - pos) {
					failClosedFromLoad("bad/truncated record length at offset " + (pos - 16));
					return;
				}
				byte[] payload = new byte[len];
				System.arraycopy(data, pos, payload, 0, len);
				pos += len;
				CRC32 c = new CRC32();
				c.update(payload);
				if ((int) c.getValue() != crc) {
					failClosedFromLoad("record CRC mismatch at offset " + (pos - len));
					return;
				}
				NbtCompound nbt;
				try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
					nbt = NbtIo.read(in);
					if (in.available() != 0) {
						throw new IOException("trailing bytes in record payload");
					}
				}
				if (nbt == null) {
					throw new IOException("null NBT payload");
				}
				applyLoadedRecord(type, nbt, seenIds);
			}
			// A transaction all of whose chunks were already confirmed durable (all ACK records on
			// disk) only lacked its RETIRE record due to a crash: retire it before resuming.
			List<Long> fullyAcked = new ArrayList<>();
			for (Tx tx : txs.values()) {
				if (!tx.beforeByChunk.isEmpty() && tx.acked.containsAll(tx.beforeByChunk.keySet())) {
					fullyAcked.add(tx.id);
				}
			}
			for (Long id : fullyAcked) {
				txs.remove(id);
				deadRecords++;
			}
			if (!fullyAcked.isEmpty()) {
				compact();
			} else if (txs.isEmpty() && deadRecords > 0) {
				// All records belong to retired transactions: rewrite the file without dead records.
				compact();
			}
			if (!txs.isEmpty()) {
				OfflineProgression.LOGGER.info("OfflineProgression journal loaded {} pending transaction(s) from {}",
						txs.size(), path);
			}
		} catch (Throwable t) {
			failClosedFromLoad("malformed journal: " + t.getClass().getSimpleName() + ": " + t.getMessage());
		}
	}

	private void applyLoadedRecord(int type, NbtCompound nbt, Set<Long> seenIds) throws IOException {
		long id = requireLong(nbt, "tx");
		if (id <= 0L) {
			throw new IOException("non-positive transaction id");
		}
		if (type == TYPE_INTENT) {
			if (!seenIds.add(id)) {
				throw new IOException("duplicate transaction id " + id);
			}
			String world = requireString(nbt, "world");
			Snapshot before = parseSnapshot(nbt, "chunks");
			if (before.chunks().isEmpty()) {
				throw new IOException("empty transaction snapshot");
			}
			if (txs.containsKey(id)) {
				throw new IOException("duplicate INTENT for " + id);
			}
			Tx tx = new Tx(id, world, before);
			txs.put(id, tx);
			nextTxId = Math.max(nextTxId, id + 1L);
			return;
		}
		Tx tx = txs.get(id);
		if (tx == null) {
			throw new IOException("record type " + type + " for unknown transaction " + id);
		}
		switch (type) {
			case TYPE_COMPLETE -> {
				if (tx.complete) {
					throw new IOException("duplicate COMPLETE for " + id);
				}
				Snapshot after = parseSnapshot(nbt, "chunks");
				if (!sameChunkSet(tx.before, after)) {
					throw new IOException("COMPLETE chunk set mismatch for " + id);
				}
				tx.setAfter(after);
			}
			case TYPE_ACK -> {
				int x = requireInt(nbt, "x");
				int z = requireInt(nbt, "z");
				long packed = ChunkPos.toLong(x, z);
				if (!tx.beforeByChunk.containsKey(packed)) {
					throw new IOException("ACK for foreign chunk " + x + "," + z + " in transaction " + id);
				}
				tx.acked.add(packed);
			}
			case TYPE_RETIRE -> {
				if (!tx.beforeByChunk.isEmpty() && !tx.acked.containsAll(tx.beforeByChunk.keySet())) {
					throw new IOException("RETIRE before all chunks acknowledged for transaction " + id);
				}
				txs.remove(id);
				deadRecords++;
			}
			default -> throw new IOException("unknown record type " + type);
		}
	}

	private static boolean sameChunkSet(Snapshot a, Snapshot b) {
		Set<Long> sa = new HashSet<>();
		Set<Long> sb = new HashSet<>();
		for (ChunkSnapshot c : a.chunks()) {
			sa.add(c.packed());
		}
		for (ChunkSnapshot c : b.chunks()) {
			sb.add(c.packed());
		}
		return sa.equals(sb);
	}

	private static int readInt(byte[] data, int pos) {
		return ((data[pos] & 0xFF) << 24) | ((data[pos + 1] & 0xFF) << 16)
				| ((data[pos + 2] & 0xFF) << 8) | (data[pos + 3] & 0xFF);
	}

	private static long readLong(byte[] data, int pos) {
		return ((long) readInt(data, pos) << 32) | (readInt(data, pos + 4) & 0xFFFFFFFFL);
	}

	private static NbtCompound toNbt(Snapshot snapshot) {
		NbtList chunks = new NbtList();
		for (ChunkSnapshot c : snapshot.chunks()) {
			NbtCompound cc = new NbtCompound();
			cc.putInt("x", c.x());
			cc.putInt("z", c.z());
			cc.putLong("stamp", c.stamp());
			cc.putLong("seen", c.offsetSeen());
			NbtList nodes = new NbtList();
			for (NodeSnapshot n : c.nodes()) {
				NbtCompound nc = new NbtCompound();
				nc.putLong("pos", n.pos());
				nc.put("state", n.state().copy());
				if (n.be() != null) {
					nc.put("be", n.be().copy());
				}
				nodes.add(nc);
			}
			cc.put("nodes", nodes);
			chunks.add(cc);
		}
		NbtCompound root = new NbtCompound();
		root.put("chunks", chunks);
		return root;
	}

	private static Snapshot parseSnapshot(NbtCompound root, String key) throws IOException {
		if (!root.contains(key, NbtElement.LIST_TYPE)) {
			throw new IOException("missing snapshot list '" + key + "'");
		}
		NbtList list = root.getList(key, NbtElement.COMPOUND_TYPE);
		if (list.size() > 4096) {
			throw new IOException("too many chunks in snapshot");
		}
		List<ChunkSnapshot> chunks = new ArrayList<>(list.size());
		Set<Long> seenChunks = new HashSet<>();
		for (int i = 0; i < list.size(); i++) {
			NbtCompound cc = list.getCompound(i);
			int x = requireInt(cc, "x");
			int z = requireInt(cc, "z");
			long packed = ChunkPos.toLong(x, z);
			if (!seenChunks.add(packed)) {
				throw new IOException("duplicate chunk in snapshot");
			}
			long stamp = requireLong(cc, "stamp");
			long seen = requireLong(cc, "seen");
			if (!cc.contains("nodes", NbtElement.LIST_TYPE)) {
				throw new IOException("missing nodes list");
			}
			NbtList nodeList = cc.getList("nodes", NbtElement.COMPOUND_TYPE);
			if (nodeList.size() > 4096) {
				throw new IOException("too many nodes in snapshot");
			}
			List<NodeSnapshot> nodes = new ArrayList<>(nodeList.size());
			Set<Long> seenNodes = new HashSet<>();
			long chunkKey = ChunkPos.toLong(x, z);
			for (int j = 0; j < nodeList.size(); j++) {
				NbtCompound nc = nodeList.getCompound(j);
				long npos = requireLong(nc, "pos");
				if (!seenNodes.add(npos)) {
					throw new IOException("duplicate node position in snapshot");
				}
				BlockPos bp = BlockPos.fromLong(npos);
				if (ChunkPos.toLong(bp.getX() >> 4, bp.getZ() >> 4) != chunkKey) {
					throw new IOException("node position outside snapshot chunk");
				}
				if (bp.getY() < -2048 || bp.getY() > 2048) {
					throw new IOException("node position out of world height");
				}
				if (!nc.contains("state", NbtElement.COMPOUND_TYPE)) {
					throw new IOException("missing node block state");
				}
				NbtCompound state = nc.getCompound("state").copy();
				if (state.isEmpty()) {
					throw new IOException("empty node block state");
				}
				NbtCompound be = null;
				if (nc.contains("be", NbtElement.COMPOUND_TYPE)) {
					be = nc.getCompound("be").copy();
					if (!be.contains("id", NbtElement.STRING_TYPE)) {
						throw new IOException("block entity snapshot missing id");
					}
					Identifier id = Identifier.tryParse(be.getString("id"));
					if (id == null) {
						throw new IOException("invalid block entity snapshot id");
					}
				}
				nodes.add(new NodeSnapshot(npos, state, be));
			}
			chunks.add(new ChunkSnapshot(x, z, stamp, seen, nodes));
		}
		return new Snapshot(chunks);
	}

	private static int requireInt(NbtCompound nbt, String key) throws IOException {
		if (!nbt.contains(key, NbtElement.INT_TYPE)) {
			throw new IOException("missing/invalid int '" + key + "'");
		}
		return nbt.getInt(key);
	}

	private static long requireLong(NbtCompound nbt, String key) throws IOException {
		if (!nbt.contains(key, NbtElement.LONG_TYPE)) {
			throw new IOException("missing/invalid long '" + key + "'");
		}
		return nbt.getLong(key);
	}

	private static String requireString(NbtCompound nbt, String key) throws IOException {
		if (!nbt.contains(key, NbtElement.STRING_TYPE)) {
			throw new IOException("missing/invalid string '" + key + "'");
		}
		String s = nbt.getString(key);
		if (s.isEmpty()) {
			throw new IOException("empty string '" + key + "'");
		}
		return s;
	}

	private static byte[] nbtBytes(NbtCompound nbt) throws IOException {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (DataOutputStream out = new DataOutputStream(bytes)) {
			NbtIo.write(nbt, out);
		}
		return bytes.toByteArray();
	}

	private byte[] recordBytes(int type, NbtCompound payload) throws IOException {
		byte[] body = nbtBytes(payload);
		if (body.length > MAX_PAYLOAD_BYTES) {
			throw new IOException("journal record too large: " + body.length);
		}
		CRC32 crc = new CRC32();
		crc.update(body);
		ByteBuffer buf = ByteBuffer.allocate(16 + body.length);
		buf.putInt(RECORD_MAGIC);
		buf.putInt(type);
		buf.putInt(body.length);
		buf.putInt((int) crc.getValue());
		buf.put(body);
		return buf.array();
	}

	private void appendRecord(int type, NbtCompound payload) throws IOException {
		byte[] rec = recordBytes(type, payload);
		if (path == null) {
			throw new IOException("journal path not initialized");
		}
		try (FileChannel ch = FileChannel.open(path, StandardOpenOption.CREATE, StandardOpenOption.READ,
				StandardOpenOption.WRITE)) {
			long size = ch.size();
			if (size == 0L) {
				writeHeader(ch);
				size = HEADER_BYTES;
			}
			ByteBuffer buf = ByteBuffer.wrap(rec);
			writeFully(ch, buf, size);
			ch.force(true);
		}
	}

	private void writeHeader(FileChannel ch) throws IOException {
		ByteBuffer header = ByteBuffer.allocate(HEADER_BYTES);
		header.putInt(HEADER_MAGIC);
		header.putInt(FILE_VERSION);
		header.putLong(journalId);
		header.putLong(Math.max(1L, nextTxId));
		header.flip();
		writeFully(ch, header, 0L);
	}

	private static void writeFully(FileChannel ch, ByteBuffer buf, long pos) throws IOException {
		long p = pos;
		while (buf.hasRemaining()) {
			int n = ch.write(buf, p);
			if (n <= 0) {
				throw new IOException("short journal write");
			}
			p += n;
		}
	}

	private void compact() {
		if (path == null) {
			return;
		}
		Path tmp = path.resolveSibling(path.getFileName() + ".tmp");
		try {
			try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE,
					StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE)) {
				writeHeader(ch);
				long pos = HEADER_BYTES;
				for (Tx tx : new ArrayList<>(txs.values())) {
					byte[] intent = recordBytes(TYPE_INTENT, intentPayload(tx));
					ByteBuffer ib = ByteBuffer.wrap(intent);
					writeFully(ch, ib, pos);
					pos += intent.length;
					if (tx.complete) {
						byte[] complete = recordBytes(TYPE_COMPLETE, completePayload(tx));
						ByteBuffer cb = ByteBuffer.wrap(complete);
						writeFully(ch, cb, pos);
						pos += complete.length;
					}
					for (Long acked : tx.acked) {
						byte[] ack = recordBytes(TYPE_ACK, ackPayload(tx.id, acked));
						ByteBuffer ab = ByteBuffer.wrap(ack);
						writeFully(ch, ab, pos);
						pos += ack.length;
					}
				}
				ch.force(true);
			}
			try {
				Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
			} catch (AtomicMoveNotSupportedException e) {
				Files.move(tmp, path, StandardCopyOption.REPLACE_EXISTING);
			}
			forceDirectory(path.getParent());
			deadRecords = 0;
		} catch (Throwable t) {
			try {
				Files.deleteIfExists(tmp);
			} catch (Throwable ignored) {
				// best effort
			}
			fail("journal compaction failed", t);
		}
	}

	private static void forceDirectory(Path dir) {
		if (dir == null) {
			return;
		}
		try (FileChannel ch = FileChannel.open(dir, StandardOpenOption.READ)) {
			ch.force(true);
		} catch (Throwable ignored) {
			// Not supported on every platform/filesystem.
		}
	}

	private static NbtCompound intentPayload(Tx tx) {
		NbtCompound nbt = toNbt(tx.before);
		nbt.putLong("tx", tx.id);
		nbt.putString("world", tx.world);
		return nbt;
	}

	private static NbtCompound completePayload(Tx tx) {
		NbtCompound nbt = toNbt(tx.after);
		nbt.putLong("tx", tx.id);
		return nbt;
	}

	private static NbtCompound ackPayload(long txId, long packedChunk) {
		NbtCompound nbt = new NbtCompound();
		nbt.putLong("tx", txId);
		nbt.putInt("x", ChunkPos.getPackedX(packedChunk));
		nbt.putInt("z", ChunkPos.getPackedZ(packedChunk));
		return nbt;
	}

	// ------------------------------------------------------------------ transaction API

	private static String worldKey(ServerWorld world) {
		return world.getRegistryKey().getValue().toString();
	}

	private static String chunkKey(ServerWorld world, ChunkPos pos) {
		return worldKey(world) + "|" + pos.toLong();
	}

	private static String chunkKey(String world, long packed) {
		return world + "|" + packed;
	}

	/** Persists the transaction intent (durably) before any inventory is modified. */
	public synchronized long beginIntent(ServerWorld world, Snapshot before) throws IOException {
		ensureLoaded(world);
		if (!healthy) {
			throw new IOException("journal unhealthy: " + unhealthyReason);
		}
		if (before == null || before.chunks().isEmpty()) {
			throw new IOException("empty transaction snapshot");
		}
		long id = nextTxId;
		Tx tx = new Tx(id, worldKey(world), before);
		NbtCompound payload = intentPayload(tx);
		try {
			appendRecord(TYPE_INTENT, payload);
		} catch (IOException e) {
			fail("failed to append INTENT", e);
			throw e;
		}
		nextTxId = id + 1L;
		txs.put(id, tx);
		fire(Stage.AFTER_INTENT_WRITE, id);
		return id;
	}

	/** Persists completion (after-state and target ledgers) before progress is advanced. */
	public synchronized void writeComplete(ServerWorld world, long txId, Snapshot after) throws IOException {
		ensureLoaded(world);
		if (!healthy) {
			throw new IOException("journal unhealthy: " + unhealthyReason);
		}
		Tx tx = txs.get(txId);
		if (tx == null) {
			throw new IOException("unknown transaction " + txId);
		}
		if (tx.complete) {
			throw new IOException("transaction already complete: " + txId);
		}
		if (!sameChunkSet(tx.before, after)) {
			throw new IOException("chunk set mismatch for transaction " + txId);
		}
		NbtCompound payload = new NbtCompound();
		NbtCompound snap = toNbt(after);
		for (String key : snap.getKeys()) {
			payload.put(key, snap.get(key).copy());
		}
		payload.putLong("tx", txId);
		try {
			appendRecord(TYPE_COMPLETE, payload);
		} catch (IOException e) {
			fail("failed to append COMPLETE", e);
			throw e;
		}
		tx.setAfter(after);
		fire(Stage.AFTER_COMPLETE_BEFORE_PROGRESS, txId);
	}

	/** Registers a committed transaction's chunks as carrying its state so serialization ACKs them. */
	public synchronized void registerApplied(ServerWorld world, long txId) {
		ensureLoaded(world);
		Tx tx = txs.get(txId);
		if (tx == null || !healthy) {
			return;
		}
		// Crash-injection point: progress has been advanced in memory but serialization has not
		// yet been told to acknowledge this transaction on the next chunk save.
		fire(Stage.AFTER_PROGRESS_BEFORE_ACK_REGISTER, txId);
		String wk = worldKey(world);
		for (ChunkSnapshot c : tx.before.chunks()) {
			if (tx.acked.contains(c.packed())) {
				continue;
			}
			appliedByChunk.computeIfAbsent(chunkKey(wk, c.packed()), k -> new LinkedHashSet<>()).add(txId);
		}
	}

	/**
	 * Marker identity for chunk NBT: applied transaction ids are only trusted on load when the
	 * stored journal id matches the currently loaded journal file.
	 */
	public synchronized long markerJournalId(ServerWorld world) {
		ensureLoaded(world);
		return healthy ? journalId : 0L;
	}

	/** Transaction ids whose target state this live chunk carries and must record in its next save. */
	public synchronized long[] appliedMarker(ServerWorld world, ChunkPos pos) {
		ensureLoaded(world);
		if (!healthy) {
			return new long[0];
		}
		LinkedHashSet<Long> applied = appliedByChunk.get(chunkKey(world, pos));
		if (applied == null || applied.isEmpty()) {
			return new long[0];
		}
		long packed = pos.toLong();
		long[] tmp = new long[applied.size()];
		int n = 0;
		for (Long id : applied) {
			Tx tx = txs.get(id);
			if (tx == null || tx.acked.contains(packed)) {
				continue;
			}
			tmp[n++] = id;
		}
		return n == tmp.length ? tmp : java.util.Arrays.copyOf(tmp, n);
	}

	private void removeApplied(long txId) {
		for (Map.Entry<String, LinkedHashSet<Long>> e : new ArrayList<>(appliedByChunk.entrySet())) {
			e.getValue().remove(txId);
			if (e.getValue().isEmpty()) {
				appliedByChunk.remove(e.getKey());
			}
		}
	}

	/**
	 * Appends a durable ACK for a chunk whose saved NBT marker proved the transaction target is
	 * persisted, and retires the transaction once every participating chunk is confirmed.
	 */
	private boolean confirmChunk(ServerWorld world, ChunkPos pos, Tx tx) {
		long packed = pos.toLong();
		if (tx.acked.contains(packed)) {
			return true;
		}
		try {
			appendRecord(TYPE_ACK, ackPayload(tx.id, packed));
		} catch (IOException e) {
			fail("failed to append ACK", e);
			return false;
		}
		tx.acked.add(packed);
		if (!tx.complete) {
			// Before-state confirmation for an incomplete transaction is durable in chunk NBT.
		}
		fire(Stage.AFTER_ACK_WRITE, tx.id);
		if (tx.acked.containsAll(tx.beforeByChunk.keySet())) {
			fire(Stage.BEFORE_RETIRE, tx.id);
			try {
				appendRecord(TYPE_RETIRE, retirePayload(tx.id));
			} catch (IOException e) {
				fail("failed to append RETIRE", e);
				return false;
			}
			txs.remove(tx.id);
			removeApplied(tx.id);
			deadRecords++;
		}
		return true;
	}

	private static NbtCompound retirePayload(long txId) {
		NbtCompound nbt = new NbtCompound();
		nbt.putLong("tx", txId);
		return nbt;
	}

	// ------------------------------------------------------------------ recovery

	/**
	 * Reconciles pending journal transactions with a freshly loaded chunk. The saved chunk NBT
	 * carries a marker listing the transaction ids whose target state was persisted with it: those
	 * chunks are acknowledged durably (and transactions whose chunks are all acknowledged are
	 * retired). Every other pending transaction touching the chunk is resolved by exact overlay:
	 * COMPLETE transactions roll forward to their after-state, INTENT-only transactions roll back
	 * to their before-state. The target ledger values are written to the in-memory ledger entry
	 * BEFORE the loader's baseline validation, and the chunk is marked dirty so its next save
	 * records the marker. Overlays are exact overwrites, so repeating recovery is idempotent.
	 */
	public synchronized boolean recoverChunk(ServerWorld world, WorldChunk chunk) {
		ensureLoaded(world);
		if (!healthy || txs.isEmpty()) {
			return false;
		}
		String wk = worldKey(world);
		ChunkPos cpos = chunk.getPos();
		long packed = cpos.toLong();
		ChunkLedger.Entry ledgerEntry = OfflineProgression.LEDGER.get(world.getRegistryKey(), cpos);
		Set<Long> markerIds = new HashSet<>();
		if (ledgerEntry != null && journalId != 0L && ledgerEntry.journalMarkerId() == journalId) {
			long[] ids = ledgerEntry.journalMarkerTx();
			if (ids != null) {
				for (long id : ids) {
					markerIds.add(id);
				}
			}
		}
		List<Tx> confirmed = new ArrayList<>();
		List<Tx> applicable = new ArrayList<>();
		for (Tx tx : txs.values()) {
			if (!tx.world.equals(wk) || !tx.beforeByChunk.containsKey(packed)) {
				continue;
			}
			if (tx.acked.contains(packed)) {
				continue;
			}
			if (markerIds.contains(tx.id)) {
				confirmed.add(tx);
			} else {
				applicable.add(tx);
			}
		}
		confirmed.sort(Comparator.comparingLong(t -> t.id));
		applicable.sort(Comparator.comparingLong(t -> t.id));
		for (Tx tx : confirmed) {
			if (!confirmChunk(world, cpos, tx)) {
				return false;
			}
		}
		boolean overlayApplied = false;
		if (!applicable.isEmpty()) {
			// Validate every target node before modifying anything, so a mismatch fails closed cleanly.
			List<ChunkSnapshot> targets = new ArrayList<>();
			List<List<BlockState>> targetStates = new ArrayList<>();
			var blockRegistry = world.getRegistryManager().get(RegistryKeys.BLOCK).getReadOnlyWrapper();
			for (Tx tx : applicable) {
				ChunkSnapshot target = tx.complete ? tx.afterByChunk.get(packed) : tx.beforeByChunk.get(packed);
				if (target == null) {
					fail("journal transaction " + tx.id + " has no target state for chunk " + cpos, null);
					return false;
				}
				List<BlockState> states = new ArrayList<>(target.nodes().size());
				for (NodeSnapshot node : target.nodes()) {
					BlockState state;
					try {
						state = NbtHelper.toBlockState(blockRegistry, node.state());
					} catch (Throwable t) {
						fail("journal overlay for tx " + tx.id + " has invalid block state in " + cpos, t);
						return false;
					}
					if (state == null) {
						fail("journal overlay for tx " + tx.id + " has unresolved block state in " + cpos, null);
						return false;
					}
					if (!(BlockPos.fromLong(node.pos()).getX() >> 4 == cpos.x
							&& BlockPos.fromLong(node.pos()).getZ() >> 4 == cpos.z)) {
						fail("journal overlay for tx " + tx.id + " references foreign position in " + cpos, null);
						return false;
					}
					if (node.be() != null) {
						BlockEntity be = chunk.getBlockEntity(BlockPos.fromLong(node.pos()));
						if (be == null || be.isRemoved()) {
							fail("journal overlay for tx " + tx.id + " references missing block entity at "
									+ BlockPos.fromLong(node.pos()) + " in " + cpos, null);
							return false;
						}
						if (!beMatchesSnapshot(be, node.be())) {
							fail("journal overlay for tx " + tx.id + " block entity type mismatch at "
									+ BlockPos.fromLong(node.pos()) + " in " + cpos, null);
							return false;
						}
					}
					states.add(state);
				}
				targets.add(target);
				targetStates.add(states);
			}
			try {
				for (int ti = 0; ti < targets.size(); ti++) {
					ChunkSnapshot target = targets.get(ti);
					List<BlockState> states = targetStates.get(ti);
					for (int ni = 0; ni < target.nodes().size(); ni++) {
						NodeSnapshot node = target.nodes().get(ni);
						BlockPos p = BlockPos.fromLong(node.pos());
						Chunk raw = chunk;
						raw.setBlockState(p, states.get(ni), false);
						if (node.be() != null) {
							BlockEntity be = chunk.getBlockEntity(p);
							if (be == null) {
								throw new IllegalStateException("block entity disappeared at " + p);
							}
							// Some vanilla block entities merge persisted fields instead of replacing
							// them: clear those transient/persisted containers so the overlay is an
							// exact overwrite and repeated recovery stays idempotent.
							if (be instanceof AbstractFurnaceBlockEntity) {
								((AbstractFurnaceBlockEntityAccessor) (Object) be)
										.offlineprogression$recipesUsed().clear();
							}
							if (be instanceof BrewingStandBlockEntity) {
								((BrewingStandBlockEntityAccessor) (Object) be)
										.offlineprogression$setSlotsEmptyLastTick(null);
							}
							be.readNbt(node.be().copy());
							be.markDirty();
							if (be instanceof HopperBlockEntity hopper) {
								((HopperBlockEntityAccessor) (Object) hopper)
										.offlineprogression$setLastTickTime(world.getTime());
							}
						}
					}
				}
			} catch (Throwable t) {
				fail("failed to apply journal overlay in chunk " + cpos, t);
				return false;
			}
			ChunkSnapshot last = targets.get(targets.size() - 1);
			ChunkLedger.Entry e = OfflineProgression.LEDGER.getOrCreate(world, cpos);
			e.setStamp(last.stamp());
			e.setOffsetSeen(last.offsetSeen());
			OfflineProgression.LEDGER.markLedgerDirty(world, e);
			chunk.setNeedsSaving(true);
			String key = chunkKey(wk, packed);
			LinkedHashSet<Long> applied = appliedByChunk.computeIfAbsent(key, k -> new LinkedHashSet<>());
			for (Tx tx : applicable) {
				applied.add(tx.id);
			}
			overlayApplied = true;
			OfflineProgression.LOGGER.info(
					"Recovered {} journal overlay(s) for chunk {} in {} (target stamp={}, seen={})",
					applicable.size(), cpos, wk, last.stamp(), last.offsetSeen());
		}
		if (txs.isEmpty() || deadRecords > COMPACT_DEAD_RECORDS) {
			compact();
		}
		return overlayApplied;
	}

	private static boolean beMatchesSnapshot(BlockEntity be, NbtCompound snapshot) {
		if (!snapshot.contains("id", NbtElement.STRING_TYPE)) {
			return true;
		}
		Identifier expected = Identifier.tryParse(snapshot.getString("id"));
		if (expected == null) {
			return false;
		}
		Identifier actual = Registries.BLOCK_ENTITY_TYPE.getId(be.getType());
		return expected.equals(actual);
	}

	/** Builds a journal chunk snapshot from live state (used by CatchupService). */
	public static ChunkSnapshot snapChunk(ServerWorld world, ChunkLedger.Entry entry, List<BlockPos> positions,
			long stamp, long offsetSeen) {
		List<NodeSnapshot> nodes = new ArrayList<>();
		Set<Long> seen = new HashSet<>();
		for (BlockPos pos : positions) {
			long packedPos = pos.asLong();
			if (!seen.add(packedPos)) {
				continue;
			}
			BlockState state = world.getBlockState(pos);
			BlockEntity be = world.getBlockEntity(pos);
			NbtCompound beNbt = null;
			if (be != null && !be.isRemoved()) {
				beNbt = be.createNbtWithId();
				beNbt.remove("x");
				beNbt.remove("y");
				beNbt.remove("z");
			}
			nodes.add(new NodeSnapshot(packedPos, NbtHelper.fromBlockState(state), beNbt));
		}
		return new ChunkSnapshot(entry.chunkPos.x, entry.chunkPos.z, stamp, offsetSeen, nodes);
	}

	/** Exposes the retained transactions' ids for diagnostics/tests. */
	public synchronized List<Long> pendingTxIds() {
		return new ArrayList<>(txs.keySet());
	}

	public synchronized Map<Long, Boolean> pendingTxCompleted() {
		Map<Long, Boolean> out = new TreeMap<>();
		for (Tx tx : txs.values()) {
			out.put(tx.id, tx.complete);
		}
		return out;
	}

	public synchronized Set<Long> ackedChunksFor(long txId) {
		Tx tx = txs.get(txId);
		return tx == null ? Set.of() : new HashSet<>(tx.acked);
	}
}
