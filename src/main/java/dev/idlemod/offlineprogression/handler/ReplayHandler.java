package dev.idlemod.offlineprogression.handler;

import net.minecraft.block.entity.BlockEntity;
import net.minecraft.server.world.ServerWorld;

/**
 * A replay handler ticks real block entities forward using the vanilla tick contract.
 *
 * <p>A handler may only be used if the block entity's tick body is a function of
 * (own state, neighbour state, per-tick counters) and does NOT read absolute time
 * (World#getTime, World#getTimeOfDay, MinecraftServer#getTicks, ...) or depend on
 * real-time firing of scheduled ticks.
 *
 * <p>The catch-up engine owns batch stepping: it pre-checks every active block entity with
 * {@link #canTick} and then applies exactly one tick to each with {@link #tickOnce}, so every
 * active block entity in a chunk receives the same number of ticks that the ledger records.
 */
public interface ReplayHandler {
	/** Stable short id used in diagnostics and developer reports (e.g. {@code furnace}). */
	default String id() {
		return getClass().getSimpleName();
	}

	boolean supports(BlockEntity be);

	/**
	 * Returns true only if ticking this block entity is a no-op from now on unless something
	 * external changes it (inventory, neighbours, ...). Used to fast-forward remaining downtime
	 * without replaying ticks. Must fail closed: return false when unsure.
	 */
	boolean isQuiescent(ServerWorld world, BlockEntity be);

	/**
	 * Returns true if one tick can be applied to this block entity right now. Must not mutate
	 * the block entity or the world. The engine calls this for every active block entity in a
	 * chunk before ticking any of them, so a failing block entity stops the chunk without
	 * partially advancing its neighbours.
	 */
	boolean canTick(ServerWorld world, BlockEntity be);

	/**
	 * Applies exactly one tick to this block entity. Called only after {@link #canTick} returned
	 * true. May throw if the tick fails; the engine counts that tick as consumed for the whole
	 * chunk and stops replaying the chunk for this visit.
	 */
	void tickOnce(ServerWorld world, BlockEntity be);
}
