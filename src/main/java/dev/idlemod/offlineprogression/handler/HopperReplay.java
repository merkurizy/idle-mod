package dev.idlemod.offlineprogression.handler;

import net.minecraft.block.BlockEntityProvider;
import net.minecraft.block.BlockState;
import net.minecraft.block.HopperBlock;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.BlockEntityTicker;
import net.minecraft.block.entity.BlockEntityType;
import net.minecraft.block.entity.HopperBlockEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

/**
 * Hopper replay: calls the vanilla ticker returned by {@link HopperBlock}.
 *
 * <p>Verified in 1.20.1 bytecode: {@code HopperBlockEntity.serverTick} decrements
 * {@code transferCooldown}, writes {@code world.getTime()} into {@code lastTickTime}, and when
 * cooldown reaches zero (and the hopper is enabled) runs insert/extract against its output and
 * input inventories. Transfer is deterministic for container inventories (slot order), but
 * hopper-to-hopper insertion adjusts the destination cooldown using both hoppers'
 * {@code lastTickTime}, so replay supplies virtual time through {@code ReplayContext} and ticks
 * connected members in global block entity ticker order.
 *
 * <p>Only the exact vanilla {@link HopperBlockEntity} with {@link BlockEntityType#HOPPER} on a
 * {@link HopperBlock} is accepted. Replay-time validation in {@code CatchupService} rejects
 * item entities, entity inventories, unsupported container endpoints, loot-table containers,
 * powered hoppers, scheduled ticks and cross-chunk interactions before any member is ticked.
 */
public final class HopperReplay implements ReplayHandler {
	@Override
	public String id() {
		return "hopper";
	}

	@Override
	public boolean supports(BlockEntity be) {
		return be != null
				&& be.getClass() == HopperBlockEntity.class
				&& be.getType() == BlockEntityType.HOPPER;
	}

	/**
	 * Per-entity quiescence is intentionally fail-closed. Hopper quiescence depends on the whole
	 * connected component (cooldowns, inventories and connected machines) and is evaluated by
	 * {@code CatchupService#isComponentQuiescent}.
	 */
	@Override
	public boolean isQuiescent(ServerWorld world, BlockEntity be) {
		return false;
	}

	@Override
	public boolean canTick(ServerWorld world, BlockEntity be) {
		if (!supports(be)) {
			return false;
		}
		HopperBlockEntity hopper = (HopperBlockEntity) be;
		if (hopper.isRemoved()) {
			return false;
		}
		BlockPos pos = hopper.getPos();
		if (world.getBlockEntity(pos) != hopper) {
			return false;
		}
		BlockState state = world.getBlockState(pos);
		if (state.getBlock().getClass() != HopperBlock.class) {
			return false;
		}
		if (!(state.getBlock() instanceof BlockEntityProvider provider)) {
			return false;
		}
		return getTicker(provider, world, state, hopper) != null;
	}

	@Override
	public void tickOnce(ServerWorld world, BlockEntity be) {
		if (!supports(be)) {
			throw new IllegalStateException("Unsupported block entity for hopper replay: " + be);
		}
		HopperBlockEntity hopper = (HopperBlockEntity) be;
		BlockPos pos = hopper.getPos();
		BlockState state = world.getBlockState(pos);
		if (state.getBlock().getClass() != HopperBlock.class) {
			throw new IllegalStateException("Block at " + pos + " is not a vanilla hopper");
		}
		if (!(state.getBlock() instanceof BlockEntityProvider provider)) {
			throw new IllegalStateException("Block at " + pos + " is not a BlockEntityProvider");
		}
		BlockEntityTicker<BlockEntity> ticker = getTicker(provider, world, state, hopper);
		if (ticker == null) {
			throw new IllegalStateException("No block entity ticker at " + pos);
		}
		ticker.tick(world, pos, state, hopper);
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	private static BlockEntityTicker<BlockEntity> getTicker(BlockEntityProvider provider, ServerWorld world,
			BlockState state, HopperBlockEntity hopper) {
		return (BlockEntityTicker<BlockEntity>) (BlockEntityTicker) provider.getTicker(
				world, state, (BlockEntityType) hopper.getType());
	}
}
