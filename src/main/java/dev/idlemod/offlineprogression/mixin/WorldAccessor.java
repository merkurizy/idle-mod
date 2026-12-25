package dev.idlemod.offlineprogression.mixin;

import net.minecraft.util.math.BlockPos;
import net.minecraft.world.chunk.BlockEntityTickInvoker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;

/**
 * Read-only access to the vanilla global block entity ticker queues.
 *
 * <p>1.20.1 {@code World} keeps the tickers in {@code blockEntityTickers} and queues tickers added
 * while the list is being iterated in {@code pendingBlockEntityTickers}. Vanilla merges pending
 * into the main list at the start of the next tick, then ticks the main list in list order. Replay
 * uses the same order instead of {@code WorldChunk#getBlockEntities()} map order.
 */
@Mixin(net.minecraft.world.World.class)
public interface WorldAccessor {
	@Accessor("blockEntityTickers")
	List<BlockEntityTickInvoker> offlineprogression$blockEntityTickers();

	@Accessor("pendingBlockEntityTickers")
	List<BlockEntityTickInvoker> offlineprogression$pendingBlockEntityTickers();
}
