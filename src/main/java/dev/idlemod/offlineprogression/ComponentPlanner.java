package dev.idlemod.offlineprogression;

import dev.idlemod.offlineprogression.handler.ReplayHandler;
import dev.idlemod.offlineprogression.mixin.DoubleInventoryAccessor;
import dev.idlemod.offlineprogression.mixin.HopperBlockEntityAccessor;
import dev.idlemod.offlineprogression.mixin.LootableContainerBlockEntityAccessor;
import dev.idlemod.offlineprogression.mixin.WorldAccessor;
import net.minecraft.block.BarrelBlock;
import net.minecraft.block.BlastFurnaceBlock;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.BrewingStandBlock;
import net.minecraft.block.ChestBlock;
import net.minecraft.block.DoubleBlockProperties;
import net.minecraft.block.FurnaceBlock;
import net.minecraft.block.HopperBlock;
import net.minecraft.block.InventoryProvider;
import net.minecraft.block.SmokerBlock;
import net.minecraft.block.TrappedChestBlock;
import net.minecraft.block.entity.BarrelBlockEntity;
import net.minecraft.block.entity.BlastFurnaceBlockEntity;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.BlockEntityType;
import net.minecraft.block.entity.BrewingStandBlockEntity;
import net.minecraft.block.entity.ChestBlockEntity;
import net.minecraft.block.entity.FurnaceBlockEntity;
import net.minecraft.block.entity.Hopper;
import net.minecraft.block.entity.HopperBlockEntity;
import net.minecraft.block.entity.LootableContainerBlockEntity;
import net.minecraft.block.entity.SmokerBlockEntity;
import net.minecraft.block.entity.TrappedChestBlockEntity;
import net.minecraft.entity.Entity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.inventory.DoubleInventory;
import net.minecraft.inventory.Inventory;
import net.minecraft.inventory.SidedInventory;
import net.minecraft.item.ItemStack;
import net.minecraft.predicate.entity.EntityPredicates;
import net.minecraft.registry.Registries;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.chunk.BlockEntityTickInvoker;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.ChunkStatus;
import net.minecraft.world.chunk.WorldChunk;
import net.minecraft.world.tick.ChunkTickScheduler;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Builds and validates the connected components of one chunk for Stage 1 replay.
 *
 * <p>A component is an undirected graph of tickable block entities (hoppers, furnaces, smokers,
 * blast furnaces, brewing stands) connected through hopper input/output inventory endpoints and
 * double-chest halves. Passive containers (chests, trapped chests, barrels) are only nodes when
 * they are endpoints of a hopper, or the other half of such a double chest.
 *
 * <p>Validation is fail closed: if a component that contains at least one epoch-eligible tickable
 * block entity has any invalid/unsupported member, a member that is not in the chunk's epoch, a
 * cross-chunk endpoint, an entity/item inventory in a hopper interaction area, a scheduled
 * block/fluid tick in the chunk, or a connected component backed by an incomplete legacy epoch,
 * the whole chunk is rejected before any member is ticked.
 */
final class ComponentPlanner {
	enum Kind {
		TICKABLE, PASSIVE, UNSUPPORTED_TICKABLE
	}

	private enum TickKind {
		HOPPER, FURNACE, SMOKER, BLAST_FURNACE, BREWING_STAND
	}

	static final class Node {
		final BlockPos pos;
		final Kind kind;
		final BlockEntity be;
		final ReplayHandler handler;
		final TickKind tickKind;
		boolean hopper;
		int order = -1;
		String failure;
		/** Resolved endpoint inventories (supported vanilla inventories only), null when absent. */
		Inventory outputInventory;
		Inventory inputInventory;

		Node(BlockPos pos, Kind kind, BlockEntity be, ReplayHandler handler, TickKind tickKind) {
			this.pos = pos;
			this.kind = kind;
			this.be = be;
			this.handler = handler;
			this.tickKind = tickKind;
		}

		boolean isHopper() {
			return kind == Kind.TICKABLE && hopper;
		}
	}

	static final class Component {
		final List<Node> members;
		final List<Node> tickables;
		final boolean quiescent;

		Component(List<Node> members, List<Node> tickables, boolean quiescent) {
			this.members = members;
			this.tickables = tickables;
			this.quiescent = quiescent;
		}
	}

	static final class Plan {
		final boolean rejected;
		final String reason;
		final List<Component> components;
		final Set<ChunkPos> chunks;

		private Plan(boolean rejected, String reason, List<Component> components, Set<ChunkPos> chunks) {
			this.rejected = rejected;
			this.reason = reason;
			this.components = components;
			this.chunks = chunks;
		}

		static Plan rejected(String reason, Set<ChunkPos> chunks) {
			return new Plan(true, reason, List.of(), new LinkedHashSet<>(chunks));
		}

		static Plan ready(List<Component> components) {
			Set<ChunkPos> chunks = new LinkedHashSet<>();
			for (Component c : components) {
				for (Node n : c.members) {
					chunks.add(new ChunkPos(n.pos.getX() >> 4, n.pos.getZ() >> 4));
				}
			}
			return new Plan(false, null, components, chunks);
		}

		boolean rejected() {
			return rejected;
		}

		String reason() {
			return reason;
		}

		List<Component> components() {
			return components;
		}

		/** Participating chunks of the planned components (or affected chunks for a rejection). */
		Set<ChunkPos> chunks() {
			return chunks;
		}
	}

	private final ServerWorld world;
	private final WorldChunk startChunk;
	private final ChunkPos startPos;
	private final List<ReplayHandler> handlers;
	private final ProgressReporter.ChunkRecord rec;

	private final Map<BlockPos, Node> nodes = new LinkedHashMap<>();
	private final Map<BlockPos, Integer> tickerOrder = new HashMap<>();
	private final Set<BlockPos> duplicateTickers = new HashSet<>();
	private final Map<BlockPos, BlockPos> parent = new HashMap<>();
	private final List<String> globalFailures = new ArrayList<>();
	private final Set<ChunkPos> collectedChunks = new LinkedHashSet<>();
	private final Set<Node> resolvedHoppers = Collections.newSetFromMap(new IdentityHashMap<>());
	private final Set<BlockPos> incomingScanned = new HashSet<>();

	ComponentPlanner(ServerWorld world, WorldChunk chunk, List<ReplayHandler> handlers,
			ProgressReporter.ChunkRecord rec) {
		this.world = world;
		this.startChunk = chunk;
		this.startPos = chunk.getPos();
		this.handlers = handlers;
		this.rec = rec;
	}

	Plan plan() {
		scanTickers();
		collectChunk(startChunk);
		int closureGuard = 0;
		while (true) {
			if (closureGuard++ > 1024) {
				globalFailures.add("component chunk closure did not converge near "
						+ startPos.x + "," + startPos.z);
				break;
			}
			discoverConnections();
			Map<BlockPos, List<Node>> closureGroups = groupNodes();
			Set<ChunkPos> needed = new LinkedHashSet<>();
			for (List<Node> group : closureGroups.values()) {
				if (!groupTouchesAnyChunk(group, collectedChunks)) {
					continue;
				}
				boolean hasEpochTickable = false;
				for (Node n : group) {
					if ((n.kind == Kind.TICKABLE || n.kind == Kind.UNSUPPORTED_TICKABLE)
							&& n.be != null && epochContains(n.be)) {
						hasEpochTickable = true;
						break;
					}
				}
				if (!hasEpochTickable) {
					continue;
				}
				for (Node n : group) {
					needed.add(chunkOf(n.pos));
				}
			}
			boolean added = false;
			for (ChunkPos cp : needed) {
				if (collectedChunks.contains(cp)) {
					continue;
				}
				WorldChunk wc = loadedChunk(cp);
				collectedChunks.add(cp);
				if (wc == null) {
					// A required participating chunk is unavailable: fail closed for the whole
					// component (never force-load chunks during discovery).
					globalFailures.add("unavailable participating chunk at " + cp.x + "," + cp.z);
					continue;
				}
				collectChunk(wc);
				added = true;
			}
			if (!added) {
				break;
			}
		}
		Map<BlockPos, List<Node>> groups = groupNodes();

		boolean rejected = !globalFailures.isEmpty();
		Set<String> rejectionReasons = new LinkedHashSet<>(globalFailures);
		List<Component> components = new ArrayList<>();

		for (List<Node> group : groups.values()) {
			if (!groupTouchesAnyChunk(group, collectedChunks)) {
				continue;
			}
			boolean hasEpochTickable = false;
			for (Node n : group) {
				if (n.kind == Kind.TICKABLE || n.kind == Kind.UNSUPPORTED_TICKABLE) {
					if (n.be != null && epochContains(n.be)) {
						hasEpochTickable = true;
						break;
					}
				}
			}
			if (!hasEpochTickable) {
				// Newly placed component (or passive-only): not eligible for replay. A component
				// with no epoch-eligible tickable does not pay or bound the chunk's ledger.
				for (Node n : group) {
					if (n.kind == Kind.TICKABLE) {
						rec.addBe(n.pos, typeId(n.be), n.handler != null ? n.handler.id() : null,
								"skipped", 0L, "not in epoch");
					}
				}
				continue;
			}

			List<String> compFailures = new ArrayList<>();
			for (Node n : group) {
				if (n.failure != null) {
					compFailures.add(n.failure);
				}
				if (n.kind == Kind.UNSUPPORTED_TICKABLE) {
					compFailures.add("unsupported tickable block entity " + typeId(n.be) + " at " + fmt(n.pos));
				} else if ((n.kind == Kind.TICKABLE || n.kind == Kind.PASSIVE) && n.be != null
						&& !epochContains(n.be)) {
					compFailures.add("non-epoch component member " + typeId(n.be) + " at " + fmt(n.pos));
				}
				if (n.kind == Kind.TICKABLE && n.handler == null) {
					compFailures.add("no replay handler for " + typeId(n.be) + " at " + fmt(n.pos));
				}
			}
			boolean connected = false;
			for (Node n : group) {
				if (n.kind == Kind.PASSIVE || n.isHopper()) {
					connected = true;
					break;
				}
			}
			if (connected) {
				for (Node n : group) {
					ChunkLedger.Entry ce = ledgerEntry(chunkOf(n.pos));
					if (ce == null || !ce.epochComplete()) {
						compFailures.add("incomplete legacy epoch for connected component at "
								+ fmt(group.get(0).pos));
						break;
					}
				}
			}
			Set<ChunkPos> groupChunks = new LinkedHashSet<>();
			for (Node n : group) {
				groupChunks.add(chunkOf(n.pos));
			}
			for (ChunkPos cp : groupChunks) {
				if (!isChunkReady(cp)) {
					compFailures.add("participating chunk not ready at " + cp.x + "," + cp.z);
				} else if (hasScheduledTicks(cp)) {
					compFailures.add("scheduled block/fluid ticks in chunk " + cp.x + "," + cp.z);
				}
			}
			if (!compFailures.isEmpty()) {
				rejected = true;
				String first = compFailures.get(0);
				for (Node n : group) {
					if (n.kind == Kind.TICKABLE) {
						rec.addBe(n.pos, typeId(n.be), n.handler != null ? n.handler.id() : null,
								"rejected", 0L, first);
					}
				}
				rejectionReasons.addAll(compFailures);
				continue;
			}

			List<Node> tickables = new ArrayList<>();
			for (Node n : group) {
				if (n.kind == Kind.TICKABLE) {
					tickables.add(n);
				}
			}
			if (!tickables.isEmpty()) {
				tickables.sort(Comparator.comparingInt(n -> n.order));
				List<Node> members = new ArrayList<>(group);
				members.sort(Comparator.comparingInt(n -> n.kind == Kind.TICKABLE ? n.order : Integer.MAX_VALUE));
				components.add(new Component(members, tickables, false));
			}
		}

		if (rejected) {
			return Plan.rejected(summarize(rejectionReasons), collectedChunks);
		}
		if (components.isEmpty()) {
			return Plan.ready(List.of());
		}
		Set<ChunkPos> participatingChunks = new LinkedHashSet<>();
		for (Component c : components) {
			for (Node n : c.members) {
				participatingChunks.add(chunkOf(n.pos));
			}
		}
		String externalHopper = externalHopperInteraction(participatingChunks);
		if (externalHopper != null) {
			for (Component c : components) {
				for (Node n : c.tickables) {
					rec.addBe(n.pos, typeId(n.be), n.handler != null ? n.handler.id() : null,
							"rejected", 0L, externalHopper);
				}
			}
			return Plan.rejected(externalHopper, participatingChunks);
		}

		List<Component> withQuiescence = new ArrayList<>(components.size());
		for (Component c : components) {
			boolean quiescent;
			try {
				quiescent = isComponentQuiescent(c);
			} catch (Throwable t) {
				OfflineProgression.LOGGER.error("Component quiescence check failed in chunk {} of {}; replaying",
						startPos, world.getRegistryKey(), t);
				OfflineProgression.DIAG.handlerErrors.incrementAndGet();
				quiescent = false;
			}
			withQuiescence.add(new Component(c.members, c.tickables, quiescent));
		}
		return Plan.ready(withQuiescence);
	}

	// ------------------------------------------------------------------ ticker discovery

	private void scanTickers() {
		WorldAccessor accessor = (WorldAccessor) (Object) world;
		List<BlockEntityTickInvoker> ordered = new ArrayList<>();
		ordered.addAll(accessor.offlineprogression$blockEntityTickers());
		ordered.addAll(accessor.offlineprogression$pendingBlockEntityTickers());
		int order = 0;
		for (BlockEntityTickInvoker invoker : ordered) {
			if (invoker == null) {
				continue;
			}
			BlockPos p = invoker.getPos();
			if (p == null) {
				continue;
			}
			if (tickerOrder.containsKey(p)) {
				duplicateTickers.add(p);
				continue;
			}
			tickerOrder.put(p, order++);
		}
	}

	private Map<BlockPos, List<Node>> groupNodes() {
		Map<BlockPos, List<Node>> groups = new LinkedHashMap<>();
		for (Node n : nodes.values()) {
			groups.computeIfAbsent(find(n.pos), k -> new ArrayList<>()).add(n);
		}
		return groups;
	}

	private boolean groupTouchesAnyChunk(List<Node> group, Set<ChunkPos> chunks) {
		for (Node n : group) {
			if (chunks.contains(chunkOf(n.pos))) {
				return true;
			}
		}
		return false;
	}

	private BlockState blockStateAt(BlockPos p) {
		WorldChunk wc = loadedChunk(chunkOf(p));
		return wc == null ? null : wc.getBlockState(p);
	}

	private BlockEntity blockEntityAt(BlockPos p) {
		WorldChunk wc = loadedChunk(chunkOf(p));
		return wc == null ? null : wc.getBlockEntity(p);
	}

	/** Null when a surrounding chunk needed for the redstone check is not loaded. */
	private Boolean safeReceivingRedstonePower(BlockPos pos) {
		ChunkPos cp = chunkOf(pos);
		for (int dx = -1; dx <= 1; dx++) {
			for (int dz = -1; dz <= 1; dz++) {
				if (loadedChunk(new ChunkPos(cp.x + dx, cp.z + dz)) == null) {
					return null;
				}
			}
		}
		try {
			return world.isReceivingRedstonePower(pos);
		} catch (Throwable t) {
			return null;
		}
	}

	private void collectChunk(WorldChunk wc) {
		if (wc == null) {
			return;
		}
		ChunkPos cp = wc.getPos();
		collectedChunks.add(cp);
		for (BlockEntity be : new ArrayList<>(wc.getBlockEntities().values())) {
			if (be == null || be.isRemoved()) {
				continue;
			}
			BlockPos pos = be.getPos();
			if (!chunkOf(pos).equals(cp)) {
				continue;
			}
			blockEntityNode(be, wc.getBlockState(pos));
		}
	}

	/**
	 * Creates and validates a node for a block entity in any loaded chunk. Supported tickables
	 * and supported passive containers are validated here; unsupported tickables become
	 * UNSUPPORTED_TICKABLE members so a component containing them is rejected fail-closed.
	 */
	private Node blockEntityNode(BlockEntity be, BlockState state) {
		if (be == null) {
			return null;
		}
		BlockPos pos = be.getPos();
		Node existing = nodes.get(pos);
		if (existing != null) {
			return existing;
		}
		TickKind tickKind = classifyTickable(be);
		if (tickKind != null) {
			ReplayHandler handler = handlerFor(be);
			Node n = new Node(pos, Kind.TICKABLE, be, handler, tickKind);
			nodes.put(pos, n);
			find(pos);
			Integer ord = tickerOrder.get(pos);
			if (ord == null) {
				setFailure(n, "missing global block entity ticker at " + fmt(pos));
			} else if (duplicateTickers.contains(pos)) {
				setFailure(n, "duplicate active block entity ticker at " + fmt(pos));
			} else {
				n.order = ord;
			}
			if (handler == null) {
				setFailure(n, "no replay handler for " + typeId(be) + " at " + fmt(pos));
			}
			if (be.isRemoved() || blockEntityAt(pos) != be) {
				setFailure(n, "block entity identity mismatch at " + fmt(pos));
			}
			Class<?> expectedBlock = expectedBlock(tickKind);
			if (state.getBlock().getClass() != expectedBlock) {
				setFailure(n, "block/type mismatch at " + fmt(pos) + ": "
						+ Registries.BLOCK.getId(state.getBlock()));
			}
			if (tickKind == TickKind.HOPPER) {
				n.hopper = true;
				if (state.getBlock() instanceof HopperBlock) {
					if (!state.get(HopperBlock.ENABLED)) {
						setFailure(n, "disabled hopper at " + fmt(pos));
					}
					Boolean powered = safeReceivingRedstonePower(pos);
					if (powered == null) {
						setFailure(n, "unavailable chunk for hopper redstone check at " + fmt(pos));
					} else if (powered) {
						setFailure(n, "powered hopper at " + fmt(pos));
					}
				}
				Identifier loot = ((LootableContainerBlockEntityAccessor) (Object) be)
						.offlineprogression$lootTableId();
				if (loot != null) {
					setFailure(n, "loot-table hopper at " + fmt(pos));
				}
			}
			return n;
		}
		if (ChunkLedger.isSupportedPassive(be, state)) {
			Node n = new Node(pos, Kind.PASSIVE, be, null, null);
			nodes.put(pos, n);
			find(pos);
			if (be.isRemoved() || blockEntityAt(pos) != be) {
				setFailure(n, "invalid passive container at " + fmt(pos));
			} else if (be instanceof LootableContainerBlockEntity
					&& ((LootableContainerBlockEntityAccessor) (Object) be).offlineprogression$lootTableId() != null) {
				setFailure(n, "loot-table container at " + fmt(pos));
			}
			return n;
		}
		boolean hasTicker = tickerOrder.containsKey(pos) || ChunkLedger.hasTicker(world, state, be);
		if (hasTicker) {
			Node n = new Node(pos, Kind.UNSUPPORTED_TICKABLE, be, null, null);
			nodes.put(pos, n);
			find(pos);
			Integer ord = tickerOrder.get(pos);
			if (ord != null) {
				n.order = ord;
			}
			setFailure(n, "unsupported tickable block entity " + typeId(be) + " at " + fmt(pos));
			return n;
		}
		return null;
	}

	private void discoverConnections() {
		int guard = 0;
		boolean changed = true;
		while (changed && guard++ < 100000) {
			changed = false;
			for (Node n : new ArrayList<>(nodes.values())) {
				if (n.isHopper() && resolvedHoppers.add(n)) {
					resolveHopper(n);
					changed = true;
				}
			}
			for (Node n : new ArrayList<>(nodes.values())) {
				if (incomingScanned.add(n.pos)) {
					scanIncoming(n);
					changed = true;
				}
			}
		}
		if (guard >= 100000) {
			globalFailures.add("component discovery did not converge near " + startPos.x + "," + startPos.z);
		}
	}

	private void resolveHopper(Node n) {
		if (!(n.be instanceof HopperBlockEntity hop) || n.kind != Kind.TICKABLE || !n.hopper) {
			return;
		}
		BlockState state = blockStateAt(n.pos);
		if (state == null || state.getBlock().getClass() != HopperBlock.class) {
			return;
		}
		Direction facing = state.get(HopperBlock.FACING);
		resolveEndpoint(n, hop, n.pos.offset(facing), false);
		resolveEndpoint(n, hop, n.pos.up(), true);
	}

	private void scanIncoming(Node node) {
		for (Direction dir : Direction.values()) {
			BlockPos candPos = node.pos.offset(dir);
			WorldChunk candChunk = loadedChunk(chunkOf(candPos));
			if (candChunk == null) {
				continue;
			}
			BlockState cs = candChunk.getBlockState(candPos);
			if (cs.getBlock().getClass() != HopperBlock.class) {
				continue;
			}
			boolean connects = candPos.up().equals(node.pos)
					|| candPos.offset(cs.get(HopperBlock.FACING)).equals(node.pos);
			if (!connects) {
				continue;
			}
			BlockEntity cbe = candChunk.getBlockEntity(candPos);
			if (!(cbe instanceof HopperBlockEntity) || cbe.isRemoved()
					|| cbe.getClass() != HopperBlockEntity.class) {
				continue;
			}
			Node existing = nodes.get(candPos);
			Node hn = existing != null ? existing : blockEntityNode(cbe, cs);
			if (hn == null) {
				addFailure(node, "unsupported hopper at " + fmt(candPos));
				continue;
			}
			union(node.pos, hn.pos);
		}
	}

	private WorldChunk loadedChunk(ChunkPos cp) {
		Chunk c = world.getChunk(cp.x, cp.z, ChunkStatus.FULL, false);
		return c instanceof WorldChunk wc ? wc : null;
	}

	private static ChunkPos chunkOf(BlockPos p) {
		return new ChunkPos(p.getX() >> 4, p.getZ() >> 4);
	}

	private ChunkLedger.Entry ledgerEntry(ChunkPos cp) {
		return OfflineProgression.LEDGER.get(world.getRegistryKey(), cp);
	}

	private boolean epochContains(BlockEntity be) {
		return epochContains(be, chunkOf(be.getPos()));
	}

	private boolean epochContains(BlockEntity be, ChunkPos cp) {
		ChunkLedger.Entry e = ledgerEntry(cp);
		if (e == null || be == null) {
			return false;
		}
		ChunkLedger.EpochEntry[] epoch = e.epoch();
		if (epoch == null) {
			return false;
		}
		Identifier typeId = Registries.BLOCK_ENTITY_TYPE.getId(be.getType());
		if (typeId == null) {
			return false;
		}
		long pos = be.getPos().asLong();
		for (ChunkLedger.EpochEntry entry : epoch) {
			if (entry.pos() == pos && entry.type().equals(typeId)) {
				return true;
			}
		}
		return false;
	}

	private boolean isChunkReady(ChunkPos cp) {
		return OfflineProgression.CATCHUP.isReady(world, cp);
	}

	private boolean hasScheduledTicks(ChunkPos cp) {
		WorldChunk wc = loadedChunk(cp);
		if (wc == null) {
			return true;
		}
		return (wc.getBlockTickScheduler() instanceof ChunkTickScheduler<?> blocks
					&& blocks.getTickCount() > 0)
				|| (wc.getFluidTickScheduler() instanceof ChunkTickScheduler<?> fluids
					&& fluids.getTickCount() > 0);
	}

	private static Class<?> expectedBlock(TickKind kind) {
		return switch (kind) {
			case HOPPER -> HopperBlock.class;
			case FURNACE -> FurnaceBlock.class;
			case SMOKER -> SmokerBlock.class;
			case BLAST_FURNACE -> BlastFurnaceBlock.class;
			case BREWING_STAND -> BrewingStandBlock.class;
		};
	}

	private static TickKind classifyTickable(BlockEntity be) {
		BlockEntityType<?> type = be.getType();
		if (be.getClass() == HopperBlockEntity.class && type == BlockEntityType.HOPPER) {
			return TickKind.HOPPER;
		}
		if (be.getClass() == FurnaceBlockEntity.class && type == BlockEntityType.FURNACE) {
			return TickKind.FURNACE;
		}
		if (be.getClass() == SmokerBlockEntity.class && type == BlockEntityType.SMOKER) {
			return TickKind.SMOKER;
		}
		if (be.getClass() == BlastFurnaceBlockEntity.class && type == BlockEntityType.BLAST_FURNACE) {
			return TickKind.BLAST_FURNACE;
		}
		if (be.getClass() == BrewingStandBlockEntity.class && type == BlockEntityType.BREWING_STAND) {
			return TickKind.BREWING_STAND;
		}
		return null;
	}

	private ReplayHandler handlerFor(BlockEntity be) {
		for (ReplayHandler handler : handlers) {
			if (handler.supports(be)) {
				return handler;
			}
		}
		return null;
	}

	// ------------------------------------------------------------------ endpoint resolution

	private void resolveEndpoint(Node hopper, HopperBlockEntity hop, BlockPos targetPos, boolean isInput) {
		ChunkPos targetChunk = chunkOf(targetPos);
		WorldChunk targetWorldChunk = loadedChunk(targetChunk);
		if (targetWorldChunk == null) {
			addFailure(hopper, "unavailable chunk for hopper " + (isInput ? "input" : "output")
					+ " at " + fmt(targetPos));
			return;
		}
		BlockState state = targetWorldChunk.getBlockState(targetPos);
		Block block = state.getBlock();
		if (block instanceof InventoryProvider) {
			addFailure(hopper, "unsupported InventoryProvider endpoint "
					+ Registries.BLOCK.getId(block) + " at " + fmt(targetPos));
			return;
		}
		BlockEntity be = null;
		if (state.hasBlockEntity() || block instanceof ChestBlock) {
			be = targetWorldChunk.getBlockEntity(targetPos);
			if (be == null) {
				addFailure(hopper, "missing block entity at endpoint " + fmt(targetPos));
				return;
			}
			if (be.isRemoved()) {
				addFailure(hopper, "removed block entity at endpoint " + fmt(targetPos));
				return;
			}
		}

		Inventory resolved = null;
		boolean resolvedBlock = false;
		if (be != null && (be instanceof ChestBlockEntity || block instanceof ChestBlock)) {
			if (!(be instanceof ChestBlockEntity) || !(block instanceof ChestBlock)) {
				addFailure(hopper, "unsupported chest endpoint at " + fmt(targetPos));
				return;
			}
			DoubleBlockProperties.Type chestType = ChestBlock.getDoubleBlockType(state);
			if (chestType != DoubleBlockProperties.Type.SINGLE) {
				Direction facing = state.get(ChestBlock.FACING);
				Direction partnerDir = chestType == DoubleBlockProperties.Type.FIRST
						? facing.rotateYCounterclockwise() : facing.rotateYClockwise();
				BlockPos partnerPos = targetPos.offset(partnerDir);
				if (loadedChunk(chunkOf(partnerPos)) == null) {
					addFailure(hopper, "unavailable chunk for double chest half at " + fmt(partnerPos));
					return;
				}
			}
			resolved = resolveChestEndpoint(hopper, (ChestBlock) block, state, targetPos, be);
			if (resolved == null) {
				return;
			}
			resolvedBlock = true;
		} else if (be != null && classifyTickable(be) != null) {
			Node target = nodes.get(be.getPos());
			if (target == null) {
				target = blockEntityNode(be, state);
			}
			if (target == null) {
				addFailure(hopper, "missing tickable member at endpoint " + fmt(targetPos));
				return;
			}
			union(hopper.pos, target.pos);
			resolved = (Inventory) be;
			resolvedBlock = true;
		} else if (be != null && ChunkLedger.isSupportedPassive(be, state)) {
			if (be instanceof LootableContainerBlockEntity
					&& ((LootableContainerBlockEntityAccessor) (Object) be).offlineprogression$lootTableId() != null) {
				addFailure(hopper, "loot-table container endpoint " + typeId(be) + " at " + fmt(targetPos));
				return;
			}
			Node target = passiveNode(be);
			union(hopper.pos, target.pos);
			resolved = (Inventory) be;
			resolvedBlock = true;
		} else if (be != null && (ChunkLedger.hasTicker(world, state, be) || be instanceof Inventory)) {
			addFailure(hopper, "unsupported inventory endpoint " + be.getClass().getSimpleName()
					+ " at " + fmt(targetPos));
			return;
		}

		if (!resolvedBlock) {
			// Vanilla falls back to entity inventories (random selection) when no block inventory
			// exists. Item entities are pulled by extract only when the input inventory is null.
			Box box = new Box(targetPos.getX(), targetPos.getY(), targetPos.getZ(),
					targetPos.getX() + 1.0, targetPos.getY() + 1.0, targetPos.getZ() + 1.0);
			List<Entity> entities = world.getOtherEntities(null, box, EntityPredicates.VALID_INVENTORIES);
			if (!entities.isEmpty()) {
				addFailure(hopper, "entity inventory in hopper endpoint area at " + fmt(targetPos));
				return;
			}
			if (isInput) {
				List<ItemEntity> items = HopperBlockEntity.getInputItemEntities(world, (Hopper) hop);
				if (!items.isEmpty()) {
					addFailure(hopper, "item entities in hopper input area at " + fmt(targetPos));
					return;
				}
			}
		}

		if (isInput) {
			hopper.inputInventory = resolved;
		} else {
			hopper.outputInventory = resolved;
		}
	}

	private Inventory resolveChestEndpoint(Node hopper, ChestBlock block, BlockState state, BlockPos targetPos,
			BlockEntity be) {
		boolean normal = be.getClass() == ChestBlockEntity.class && be.getType() == BlockEntityType.CHEST
				&& block.getClass() == ChestBlock.class;
		boolean trapped = be.getClass() == TrappedChestBlockEntity.class
				&& be.getType() == BlockEntityType.TRAPPED_CHEST
				&& block.getClass() == TrappedChestBlock.class;
		if (!normal && !trapped) {
			addFailure(hopper, "unsupported/mismatched chest endpoint at " + fmt(targetPos));
			return null;
		}
		if (((LootableContainerBlockEntityAccessor) (Object) be).offlineprogression$lootTableId() != null) {
			addFailure(hopper, "loot-table chest endpoint at " + fmt(targetPos));
			return null;
		}
		Inventory inventory;
		try {
			inventory = ChestBlock.getInventory(block, state, world, targetPos, true);
		} catch (Throwable t) {
			addFailure(hopper, "chest resolution threw at " + fmt(targetPos));
			return null;
		}
		if (inventory == null) {
			addFailure(hopper, "unresolved chest endpoint at " + fmt(targetPos));
			return null;
		}
		DoubleBlockProperties.Type type = ChestBlock.getDoubleBlockType(state);
		if (inventory instanceof DoubleInventory dbl) {
			if (type == DoubleBlockProperties.Type.SINGLE) {
				addFailure(hopper, "double chest with SINGLE state at " + fmt(targetPos));
				return null;
			}
			DoubleInventoryAccessor accessor = (DoubleInventoryAccessor) (Object) dbl;
			Inventory first = accessor.offlineprogression$first();
			Inventory second = accessor.offlineprogression$second();
			if (!(first instanceof ChestBlockEntity half1) || !(second instanceof ChestBlockEntity half2)) {
				addFailure(hopper, "unexpected double chest halves at " + fmt(targetPos));
				return null;
			}
			if (!validateChestHalf(hopper, half1, normal) || !validateChestHalf(hopper, half2, normal)) {
				return null;
			}
			if (!half1.getPos().equals(targetPos) && !half2.getPos().equals(targetPos)) {
				addFailure(hopper, "double chest resolution mismatch at " + fmt(targetPos));
				return null;
			}
			Node n1 = passiveNode(half1);
			Node n2 = passiveNode(half2);
			union(hopper.pos, n1.pos);
			union(hopper.pos, n2.pos);
			union(n1.pos, n2.pos);
			return dbl;
		}
		if (inventory instanceof ChestBlockEntity single) {
			if (type != DoubleBlockProperties.Type.SINGLE) {
				// Vanilla treats an orphan half as a single chest; keep this conservative and
				// reject it so a broken/partial double chest is never replayed silently.
				addFailure(hopper, "orphan double chest half at " + fmt(targetPos));
				return null;
			}
			if (!single.getPos().equals(targetPos) || !validateChestHalf(hopper, single, normal)) {
				if (single.getPos() != null && !single.getPos().equals(targetPos)) {
					addFailure(hopper, "chest resolution mismatch at " + fmt(targetPos));
				}
				return null;
			}
			Node n = passiveNode(single);
			union(hopper.pos, n.pos);
			return single;
		}
		addFailure(hopper, "unexpected chest inventory at " + fmt(targetPos));
		return null;
	}

	private boolean validateChestHalf(Node hopper, ChestBlockEntity half, boolean expectNormal) {
		BlockPos p = half.getPos();
		if (p == null) {
			addFailure(hopper, "invalid chest half position");
			return false;
		}
		if (loadedChunk(chunkOf(p)) == null) {
			addFailure(hopper, "unavailable chunk for chest half at " + fmt(p));
			return false;
		}
		WorldChunk halfChunk = loadedChunk(chunkOf(p));
		if (halfChunk == null || half.isRemoved() || halfChunk.getBlockEntity(p) != half) {
			addFailure(hopper, "invalid chest half at " + fmt(p));
			return false;
		}
		BlockState s = halfChunk.getBlockState(p);
		boolean normal = half.getClass() == ChestBlockEntity.class && half.getType() == BlockEntityType.CHEST
				&& s.getBlock().getClass() == ChestBlock.class;
		boolean trapped = half.getClass() == TrappedChestBlockEntity.class
				&& half.getType() == BlockEntityType.TRAPPED_CHEST
				&& s.getBlock().getClass() == TrappedChestBlock.class;
		if (!normal && !trapped) {
			addFailure(hopper, "unsupported chest half at " + fmt(p));
			return false;
		}
		if (normal != expectNormal) {
			addFailure(hopper, "mismatched double chest halves at " + fmt(p));
			return false;
		}
		if (((LootableContainerBlockEntityAccessor) (Object) half).offlineprogression$lootTableId() != null) {
			addFailure(hopper, "loot-table chest half at " + fmt(p));
			return false;
		}
		return true;
	}

	private Node passiveNode(BlockEntity be) {
		Node existing = nodes.get(be.getPos());
		if (existing != null) {
			return existing;
		}
		BlockState state = blockStateAt(be.getPos());
		Node n = blockEntityNode(be, state);
		if (n != null) {
			return n;
		}
		n = new Node(be.getPos(), Kind.PASSIVE, be, null, null);
		setFailure(n, "invalid passive container at " + fmt(be.getPos()));
		nodes.put(n.pos, n);
		find(n.pos);
		return n;
	}

	/**
	 * Rejects any cross-chunk hopper interaction into a participating chunk that was not
	 * discovered as a validated, connected member of the component. Hoppers wholly inside one
	 * chunk were already discovered and resolved by the normal node graph.
	 */
	private String externalHopperInteraction(Set<ChunkPos> participatingChunks) {
		Set<ChunkPos> scanned = new HashSet<>();
		for (ChunkPos cp : participatingChunks) {
			for (int dx = -1; dx <= 1; dx++) {
				for (int dz = -1; dz <= 1; dz++) {
					ChunkPos source = new ChunkPos(cp.x + dx, cp.z + dz);
					if (!scanned.add(source)) {
						continue;
					}
					WorldChunk worldChunk = loadedChunk(source);
					if (worldChunk == null) {
						continue;
					}
					for (BlockEntity be : worldChunk.getBlockEntities().values()) {
						if (!(be instanceof HopperBlockEntity) || be.isRemoved()
								|| be.getClass() != HopperBlockEntity.class) {
							continue;
						}
						BlockPos pos = be.getPos();
						BlockState state = worldChunk.getBlockState(pos);
						if (state.getBlock().getClass() != HopperBlock.class) {
							continue;
						}
						BlockPos target = pos.offset(state.get(HopperBlock.FACING));
						ChunkPos targetChunk = chunkOf(target);
						if (targetChunk.equals(source) || !participatingChunks.contains(targetChunk)) {
							continue;
						}
						// A neighbouring hopper only interacts with this component if its output
						// actually targets a discovered node (supported inventory/container/machine)
						// in the participating chunk. Hoppers facing air or non-inventory blocks do
						// not affect the component.
						Node tn = nodes.get(target);
						if (tn == null) {
							continue;
						}
						Node hn = nodes.get(pos);
						if (hn == null) {
							return "cross-chunk hopper interaction from " + fmt(pos) + " into " + fmt(target);
						}
						if (!find(hn.pos).equals(find(tn.pos))) {
							return "cross-chunk hopper interaction from " + fmt(pos) + " into non-component "
									+ fmt(target);
						}
					}
				}
			}
		}
		return null;
	}

	// ------------------------------------------------------------------ quiescence

	private boolean isComponentQuiescent(Component component) {
		for (Node n : component.tickables) {
			if (n.isHopper()) {
				if (!isHopperQuiescent(n)) {
					return false;
				}
			} else if (!n.handler.isQuiescent(world, n.be)) {
				return false;
			}
		}
		return true;
	}

	private boolean isHopperQuiescent(Node node) {
		HopperBlockEntity hopper = (HopperBlockEntity) node.be;
		HopperBlockEntityAccessor accessor = (HopperBlockEntityAccessor) (Object) hopper;
		if (accessor.offlineprogression$transferCooldown() != 0) {
			return false;
		}
		BlockState state = world.getBlockState(node.pos);
		if (state.getBlock().getClass() != HopperBlock.class || !state.get(HopperBlock.ENABLED)) {
			return false;
		}
		if (!hopper.isEmpty() && node.outputInventory != null
				&& canHopperInsert(hopper, state, node.outputInventory)) {
			return false;
		}
		if (!isHopperFull(hopper) && node.inputInventory != null
				&& canHopperExtract(hopper, node.inputInventory)) {
			return false;
		}
		return true;
	}

	private static boolean canHopperInsert(HopperBlockEntity hopper, BlockState state, Inventory output) {
		Direction direction = state.get(HopperBlock.FACING).getOpposite();
		if (isInventoryFull(output, direction)) {
			return false;
		}
		for (int slot = 0; slot < hopper.size(); slot++) {
			ItemStack stack = hopper.getStack(slot);
			if (stack.isEmpty()) {
				continue;
			}
			if (canMoveInto(output, direction, stack)) {
				return true;
			}
		}
		return false;
	}

	private static boolean canHopperExtract(HopperBlockEntity hopper, Inventory input) {
		Direction direction = Direction.DOWN;
		int[] slots = availableSlots(input, direction);
		for (int slot : slots) {
			if (slot < 0 || slot >= input.size()) {
				continue;
			}
			ItemStack stack = input.getStack(slot);
			if (stack.isEmpty()) {
				continue;
			}
			if (!input.canTransferTo(hopper, slot, stack)) {
				continue;
			}
			if (input instanceof SidedInventory sided && !sided.canExtract(slot, stack, direction)) {
				continue;
			}
			if (canMoveInto(hopper, null, stack)) {
				return true;
			}
		}
		return false;
	}

	private static boolean isHopperFull(HopperBlockEntity hopper) {
		for (int slot = 0; slot < hopper.size(); slot++) {
			ItemStack stack = hopper.getStack(slot);
			if (stack.isEmpty() || stack.getCount() != stack.getMaxCount()) {
				return false;
			}
		}
		return true;
	}

	private static boolean isInventoryFull(Inventory inventory, Direction direction) {
		int[] slots = availableSlots(inventory, direction);
		for (int slot : slots) {
			if (slot < 0 || slot >= inventory.size()) {
				continue;
			}
			ItemStack stack = inventory.getStack(slot);
			if (stack.isEmpty() || stack.getCount() < stack.getMaxCount()) {
				return false;
			}
		}
		return true;
	}

	private static int[] availableSlots(Inventory inventory, Direction direction) {
		// Vanilla HopperBlockEntity#transfer only filters by side when a direction is supplied
		// (insertion/extraction from a sided destination). With direction == null (e.g. a hopper
		// pulling into itself) every slot of a SidedInventory is eligible.
		if (direction != null && inventory instanceof SidedInventory sided) {
			return sided.getAvailableSlots(direction);
		}
		int[] slots = new int[inventory.size()];
		for (int i = 0; i < slots.length; i++) {
			slots[i] = i;
		}
		return slots;
	}

	private static boolean canInsert(Inventory inventory, ItemStack stack, int slot, Direction direction) {
		if (!inventory.isValid(slot, stack)) {
			return false;
		}
		if (inventory instanceof SidedInventory sided) {
			return sided.canInsert(slot, stack, direction);
		}
		return true;
	}

	private static boolean canMoveInto(Inventory destination, Direction direction, ItemStack stack) {
		if (stack.isEmpty()) {
			return false;
		}
		int[] slots = availableSlots(destination, direction);
		for (int slot : slots) {
			if (slot < 0 || slot >= destination.size()) {
				continue;
			}
			if (!canInsert(destination, stack, slot, direction)) {
				continue;
			}
			ItemStack existing = destination.getStack(slot);
			if (existing.isEmpty()) {
				return true;
			}
			if (ItemStack.canCombine(existing, stack)
					&& existing.getCount() <= existing.getMaxCount()
					&& stack.getMaxCount() > existing.getCount()) {
				return true;
			}
		}
		return false;
	}

	// ------------------------------------------------------------------ helpers

	private static String typeId(BlockEntity be) {
		if (be == null) {
			return "unknown";
		}
		Identifier id = Registries.BLOCK_ENTITY_TYPE.getId(be.getType());
		return id != null ? id.toString() : "unknown";
	}

	private static String fmt(BlockPos pos) {
		return pos == null ? "?" : pos.getX() + "," + pos.getY() + "," + pos.getZ();
	}

	private static void setFailure(Node node, String failure) {
		if (node.failure == null) {
			node.failure = failure;
		}
	}

	private void addFailure(Node node, String failure) {
		setFailure(node, failure);
	}

	private String summarize(Set<String> failures) {
		StringBuilder sb = new StringBuilder();
		int shown = 0;
		for (String f : failures) {
			if (shown > 0) {
				sb.append("; ");
			}
			sb.append(f);
			shown++;
			if (shown >= 4) {
				if (failures.size() > shown) {
					sb.append("; ... (").append(failures.size() - shown).append(" more)");
				}
				break;
			}
		}
		return sb.toString();
	}

	private BlockPos find(BlockPos p) {
		BlockPos q = parent.get(p);
		if (q == null) {
			parent.put(p, p);
			return p;
		}
		if (q.equals(p)) {
			return p;
		}
		BlockPos root = find(q);
		parent.put(p, root);
		return root;
	}

	private void union(BlockPos a, BlockPos b) {
		BlockPos ra = find(a);
		BlockPos rb = find(b);
		if (!ra.equals(rb)) {
			parent.put(ra, rb);
		}
	}
}
