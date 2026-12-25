package dev.idlemod.offlineprogression.handler;

import dev.idlemod.offlineprogression.mixin.BrewingStandBlockEntityAccessor;
import net.minecraft.block.BlockEntityProvider;
import net.minecraft.block.BlockState;
import net.minecraft.block.BrewingStandBlock;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.BlockEntityTicker;
import net.minecraft.block.entity.BlockEntityType;
import net.minecraft.block.entity.BrewingStandBlockEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.recipe.BrewingRecipeRegistry;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

/**
 * Brewing stand replay: calls the vanilla ticker returned by the block itself.
 *
 * <p>Verified in 1.20.1 bytecode: {@code BrewingStandBlockEntity#tick} reads no absolute time.
 * It only uses {@code brewTime}, {@code fuel}, the five inventory slots, the world's
 * {@link BrewingRecipeRegistry} (recipe data), and {@code slotsEmptyLastTick}; it writes the
 * three bottle block-state properties and calls {@code markDirty}. Crafting also emits a world
 * event (1035) and, only for ingredients with a recipe remainder, spawns the remainder item.
 * Vanilla brewing ingredients have no recipe remainder, so vanilla replay is side-effect free
 * apart from the stand's own state and block state.
 *
 * <p>Only the exact vanilla {@link BrewingStandBlockEntity} with
 * {@link BlockEntityType#BREWING_STAND} on a {@link BrewingStandBlock} is accepted. Modded
 * subclasses, custom block entity types and custom brewing-stand blocks are rejected until an
 * explicit handler is registered for them.
 *
 * <p>Quiescence mirrors the tick's early-exit conditions:
 * <ul>
 *   <li>{@code brewTime > 0}: a brew is in progress, every tick changes state.</li>
 *   <li>{@code fuel <= 0} with blaze powder in the fuel slot: the vanilla tick consumes one blaze
 *       powder even when no potion can be brewed, so the first tick is not a no-op.</li>
 *   <li>{@code fuel > 0} and a valid ingredient with a matching potion recipe: a new 400-tick brew
 *       starts on the next tick.</li>
 * </ul>
 * Otherwise the tick only (at most once after load) refreshes the transient
 * {@code slotsEmptyLastTick} / bottle block state, then remains a no-op without external changes.
 */
public final class BrewingStandReplay implements ReplayHandler {
	// BrewingStandBlockEntity: potion slots 0..2, ingredient slot 3, fuel slot 4.
	private static final int POTION_SLOTS = 3;
	private static final int INGREDIENT_SLOT = 3;
	private static final int FUEL_SLOT = 4;

	@Override
	public String id() {
		return "brewing_stand";
	}

	@Override
	public boolean supports(BlockEntity be) {
		return be != null
				&& be.getClass() == BrewingStandBlockEntity.class
				&& be.getType() == BlockEntityType.BREWING_STAND;
	}

	@Override
	public boolean isQuiescent(ServerWorld world, BlockEntity be) {
		if (!supports(be)) {
			return false;
		}
		BrewingStandBlockEntity stand = (BrewingStandBlockEntity) be;
		// Reject custom blocks that merely host a vanilla brewing stand block entity: they are not
		// covered by the vanilla ticker contract and must be forfeited/failed, never fast-forwarded.
		BlockState state = world.getBlockState(stand.getPos());
		if (state.getBlock().getClass() != BrewingStandBlock.class) {
			return false;
		}
		// A mismatch between the inventory bottle slots and the bottle block-state properties is
		// corrected by the next tick, so it is not quiescent.
		for (int slot = 0; slot < POTION_SLOTS; slot++) {
			boolean expected = !stand.getStack(slot).isEmpty();
			if (state.get(BrewingStandBlock.BOTTLE_PROPERTIES[slot]) != expected) {
				return false;
			}
		}
		BrewingStandBlockEntityAccessor accessor = (BrewingStandBlockEntityAccessor) stand;
		// The vanilla tick syncs slotsEmptyLastTick (and rewrites the bottle block state from it)
		// whenever it differs from the current inventory occupancy. A freshly loaded stand has a
		// zero-initialized array until its first tick, so treat a mismatch as non-quiescent.
		boolean[] lastEmpty = accessor.offlineprogression$slotsEmptyLastTick();
		for (int slot = 0; slot < POTION_SLOTS; slot++) {
			boolean expectedEmpty = !stand.getStack(slot).isEmpty();
			if (lastEmpty == null || lastEmpty.length <= slot || lastEmpty[slot] != expectedEmpty) {
				return false;
			}
		}

		if (accessor.offlineprogression$brewTime() > 0) {
			return false;
		}
		int fuel = accessor.offlineprogression$fuel();
		ItemStack fuelStack = stand.getStack(FUEL_SLOT);
		if (fuel <= 0 && fuelStack.isOf(Items.BLAZE_POWDER)) {
			// The tick refuels from blaze powder before checking recipes, even with no valid potion.
			return false;
		}
		// canCraft mirror (BrewingStandBlockEntity#canCraft in Yarn 1.20.1): a valid ingredient
		// with a brewing recipe for at least one potion slot will start a new 400-tick brew on
		// the next tick while fuel is available.
		ItemStack ingredient = stand.getStack(INGREDIENT_SLOT);
		if (fuel > 0 && !ingredient.isEmpty()
				&& BrewingRecipeRegistry.isValidIngredient(ingredient)) {
			for (int slot = 0; slot < POTION_SLOTS; slot++) {
				ItemStack potion = stand.getStack(slot);
				if (!potion.isEmpty() && BrewingRecipeRegistry.hasRecipe(potion, ingredient)) {
					return false;
				}
			}
		}
		return true;
	}

	@Override
	public boolean canTick(ServerWorld world, BlockEntity be) {
		if (!supports(be)) {
			return false;
		}
		BrewingStandBlockEntity stand = (BrewingStandBlockEntity) be;
		if (stand.isRemoved()) {
			return false;
		}
		BlockPos pos = stand.getPos();
		if (world.getBlockEntity(pos) != stand) {
			return false;
		}
		BlockState state = world.getBlockState(pos);
		if (state.getBlock().getClass() != BrewingStandBlock.class) {
			return false;
		}
		if (!(state.getBlock() instanceof BlockEntityProvider provider)) {
			return false;
		}
		return getTicker(provider, world, state, stand) != null;
	}

	@Override
	public void tickOnce(ServerWorld world, BlockEntity be) {
		if (!supports(be)) {
			throw new IllegalStateException("Unsupported block entity for brewing stand replay: " + be);
		}
		BrewingStandBlockEntity stand = (BrewingStandBlockEntity) be;
		BlockPos pos = stand.getPos();
		// Re-read the block state every tick: the stand flips its bottle properties.
		BlockState state = world.getBlockState(pos);
		if (state.getBlock().getClass() != BrewingStandBlock.class) {
			throw new IllegalStateException("Block at " + pos + " is not a vanilla brewing stand");
		}
		if (!(state.getBlock() instanceof BlockEntityProvider provider)) {
			throw new IllegalStateException("Block at " + pos + " is not a BlockEntityProvider");
		}
		BlockEntityTicker<BlockEntity> ticker = getTicker(provider, world, state, stand);
		if (ticker == null) {
			throw new IllegalStateException("No block entity ticker at " + pos);
		}
		ticker.tick(world, pos, state, stand);
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	private static BlockEntityTicker<BlockEntity> getTicker(BlockEntityProvider provider, ServerWorld world,
			BlockState state, BrewingStandBlockEntity stand) {
		return (BlockEntityTicker<BlockEntity>) (BlockEntityTicker) provider.getTicker(
				world, state, (BlockEntityType) stand.getType());
	}
}
