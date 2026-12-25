package dev.idlemod.offlineprogression.handler;

import dev.idlemod.offlineprogression.mixin.AbstractFurnaceBlockEntityAccessor;
import net.minecraft.block.AbstractFurnaceBlock;
import net.minecraft.block.BlockEntityProvider;
import net.minecraft.block.BlockState;
import net.minecraft.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.block.entity.BlastFurnaceBlockEntity;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.BlockEntityTicker;
import net.minecraft.block.entity.BlockEntityType;
import net.minecraft.block.entity.FurnaceBlockEntity;
import net.minecraft.block.entity.SmokerBlockEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ItemStack;
import net.minecraft.recipe.AbstractCookingRecipe;
import net.minecraft.recipe.Recipe;
import net.minecraft.recipe.RecipeManager;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;

/**
 * Furnace replay: calls the vanilla ticker returned by the block itself.
 *
 * <p>Verified in 1.20.1 bytecode: AbstractFurnaceBlockEntity#tick reads no absolute time;
 * it only uses burnTime/cookTime/cookTimeTotal, its inventory,
 * RecipeManager.MatchGetter (cached, world-registry based) and sets the LIT block state
 * only when the burning state flips.
 *
 * <p>Only the three vanilla furnace family block entity types are accepted (furnace, smoker,
 * blast furnace). A modded block entity that happens to extend AbstractFurnaceBlockEntity may
 * override its ticker or fields, so it is not replayed unless an explicit handler is registered.
 *
 * <p>This is not an arithmetic furnace model: the real tick runs, so RecipesUsed (XP),
 * fuel consumption, stack merging and the LIT block property behave exactly like vanilla.
 *
 * <p>Quiescence: with {@code burnTime == 0 && cookTime == 0} the vanilla tick is a no-op unless
 * the furnace can ignite on this tick (fuel with fuelTime > 0, smeltable input with a recipe
 * match, and output that can accept the recipe result). In that state every future tick is also
 * a no-op without external changes, so remaining downtime can be fast-forwarded.
 */
public final class FurnaceReplay implements ReplayHandler {
	// AbstractFurnaceBlockEntity.INPUT_SLOT_INDEX / FUEL_SLOT_INDEX / OUTPUT_SLOT_INDEX (Yarn 1.20.1)
	private static final int INPUT_SLOT = 0;
	private static final int FUEL_SLOT = 1;
	private static final int OUTPUT_SLOT = 2;

	@Override
	public String id() {
		return "furnace";
	}

	@Override
	public boolean supports(BlockEntity be) {
		if (be == null) {
			return false;
		}
		BlockEntityType<?> type = be.getType();
		if (type == BlockEntityType.FURNACE) {
			return be.getClass() == FurnaceBlockEntity.class;
		}
		if (type == BlockEntityType.SMOKER) {
			return be.getClass() == SmokerBlockEntity.class;
		}
		if (type == BlockEntityType.BLAST_FURNACE) {
			return be.getClass() == BlastFurnaceBlockEntity.class;
		}
		return false;
	}

	@Override
	public boolean isQuiescent(ServerWorld world, BlockEntity be) {
		if (!supports(be)) {
			return false;
		}
		AbstractFurnaceBlockEntity furnace = (AbstractFurnaceBlockEntity) be;
		AbstractFurnaceBlockEntityAccessor accessor = (AbstractFurnaceBlockEntityAccessor) furnace;
		BlockState state = world.getBlockState(furnace.getPos());
		if (!(state.getBlock() instanceof AbstractFurnaceBlock)) {
			return false;
		}
		if (accessor.offlineprogression$burnTime() > 0 || accessor.offlineprogression$cookTime() > 0) {
			return false;
		}
		// A stale LIT=true block state with burnTime == 0 is corrected by the next vanilla tick
		// (bl != isBurning() branch), so it is not quiescent.
		if (state.get(AbstractFurnaceBlock.LIT)) {
			return false;
		}
		ItemStack input = furnace.getStack(INPUT_SLOT);
		if (input.isEmpty()) {
			return true;
		}
		ItemStack fuel = furnace.getStack(FUEL_SLOT);
		if (fuel.isEmpty() || accessor.offlineprogression$getFuelTime(fuel) <= 0) {
			return true;
		}
		RecipeManager.MatchGetter<Inventory, ? extends AbstractCookingRecipe> matchGetter =
				accessor.offlineprogression$matchGetter();
		if (matchGetter == null) {
			return false;
		}
		// Match against the real furnace inventory exactly like the vanilla tick does.
		var match = matchGetter.getFirstMatch(furnace, world);
		if (match.isEmpty()) {
			return true;
		}
		// Inline canAcceptRecipeOutput logic in 1.20.1: if the recipe output can be accepted,
		// the next tick ignites/continues work, so the furnace is NOT quiescent.
		AbstractCookingRecipe recipe = match.get();
		if (recipe == null) {
			return false;
		}
		ItemStack result = recipe.getOutput(world.getRegistryManager());
		if (result.isEmpty()) {
			return true;
		}
		ItemStack output = furnace.getStack(OUTPUT_SLOT);
		if (output.isEmpty()) {
			return false;
		}
		if (!ItemStack.areItemsEqual(output, result)) {
			// Output blocked by a different item: burning now would be a no-op until externally changed.
			return true;
		}
		int maxCountPerStack = furnace.getMaxCountPerStack();
		if (output.getCount() < maxCountPerStack && output.getCount() < output.getMaxCount()) {
			return false;
		}
		return output.getCount() >= result.getMaxCount();
	}

	@Override
	public boolean canTick(ServerWorld world, BlockEntity be) {
		if (!supports(be)) {
			return false;
		}
		AbstractFurnaceBlockEntity furnace = (AbstractFurnaceBlockEntity) be;
		if (furnace.isRemoved()) {
			return false;
		}
		BlockPos pos = furnace.getPos();
		if (world.getBlockEntity(pos) != furnace) {
			return false;
		}
		BlockState state = world.getBlockState(pos);
		if (!(state.getBlock() instanceof BlockEntityProvider provider)) {
			return false;
		}
		return getTicker(provider, world, state, furnace) != null;
	}

	@Override
	public void tickOnce(ServerWorld world, BlockEntity be) {
		if (!supports(be)) {
			throw new IllegalStateException("Unsupported block entity for furnace replay: " + be);
		}
		AbstractFurnaceBlockEntity furnace = (AbstractFurnaceBlockEntity) be;
		BlockPos pos = furnace.getPos();
		// Re-read the block state every tick: the furnace flips LIT at burn start/end.
		BlockState state = world.getBlockState(pos);
		if (!(state.getBlock() instanceof BlockEntityProvider provider)) {
			throw new IllegalStateException("Block at " + pos + " is not a BlockEntityProvider");
		}
		BlockEntityTicker<BlockEntity> ticker = getTicker(provider, world, state, furnace);
		if (ticker == null) {
			throw new IllegalStateException("No block entity ticker at " + pos);
		}
		ticker.tick(world, pos, state, furnace);
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	private static BlockEntityTicker<BlockEntity> getTicker(BlockEntityProvider provider, ServerWorld world,
			BlockState state, AbstractFurnaceBlockEntity furnace) {
		// BlockEntityProvider#getTicker is generic in the BlockEntityType; the furnace's type is
		// FURNACE/BLAST_FURNACE/SMOKER and the provider validates it.
		return (BlockEntityTicker<BlockEntity>) (BlockEntityTicker) provider.getTicker(
				world, state, (BlockEntityType) furnace.getType());
	}
}
