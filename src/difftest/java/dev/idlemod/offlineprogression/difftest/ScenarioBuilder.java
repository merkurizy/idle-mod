package dev.idlemod.offlineprogression.difftest;

import net.minecraft.block.AbstractFurnaceBlock;
import net.minecraft.block.BarrelBlock;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.BrewingStandBlock;
import net.minecraft.block.ChestBlock;
import net.minecraft.block.HopperBlock;
import net.minecraft.block.TrappedChestBlock;
import net.minecraft.block.enums.ChestType;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.BrewingStandBlockEntity;
import net.minecraft.block.entity.HopperBlockEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.nbt.NbtList;
import net.minecraft.potion.PotionUtil;
import net.minecraft.potion.Potions;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Direction;

import java.util.List;

/**
 * Test-only deterministic setup helper. All relative coordinates are offsets from the
 * chunk-local base position passed to the constructor.
 */
final class ScenarioBuilder {
	record SlotStack(int slot, ItemStack stack) {
	}

	final ServerWorld world;
	final BlockPos base;

	ScenarioBuilder(ServerWorld world, BlockPos base) {
		this.world = world;
		this.base = base;
	}

	BlockPos pos(int x, int y, int z) {
		return base.add(x, y, z);
	}

	void place(int x, int y, int z, BlockState state) {
		world.setBlockState(pos(x, y, z), state, Block.NOTIFY_ALL);
	}

	void placeHopper(int x, int y, int z, Direction facing) {
		place(x, y, z, Blocks.HOPPER.getDefaultState()
				.with(HopperBlock.FACING, facing)
				.with(HopperBlock.ENABLED, true));
	}

	void placeFurnace(int x, int y, int z) {
		place(x, y, z, Blocks.FURNACE.getDefaultState().with(AbstractFurnaceBlock.LIT, false));
	}

	void placeSmoker(int x, int y, int z) {
		place(x, y, z, Blocks.SMOKER.getDefaultState().with(AbstractFurnaceBlock.LIT, false));
	}

	void placeBlastFurnace(int x, int y, int z) {
		place(x, y, z, Blocks.BLAST_FURNACE.getDefaultState().with(AbstractFurnaceBlock.LIT, false));
	}

	void placeBrewingStand(int x, int y, int z) {
		BlockState state = Blocks.BREWING_STAND.getDefaultState();
		for (int i = 0; i < BrewingStandBlock.BOTTLE_PROPERTIES.length; i++) {
			state = state.with(BrewingStandBlock.BOTTLE_PROPERTIES[i], false);
		}
		place(x, y, z, state);
	}

	void placeChest(int x, int y, int z, Direction facing) {
		place(x, y, z, Blocks.CHEST.getDefaultState()
				.with(ChestBlock.FACING, facing)
				.with(ChestBlock.CHEST_TYPE, ChestType.SINGLE));
	}

	void placeTrappedChest(int x, int y, int z, Direction facing) {
		place(x, y, z, Blocks.TRAPPED_CHEST.getDefaultState()
				.with(TrappedChestBlock.FACING, facing)
				.with(TrappedChestBlock.CHEST_TYPE, ChestType.SINGLE));
	}

	void placeBarrel(int x, int y, int z) {
		place(x, y, z, Blocks.BARREL.getDefaultState().with(BarrelBlock.FACING, Direction.UP));
	}

	/**
	 * Places a double chest along +X (west half at x, east half at x+1), both facing NORTH so
	 * the west half is LEFT and the east half is RIGHT per vanilla chest placement rules.
	 */
	void placeDoubleChestX(int x, int y, int z) {
		BlockState west = Blocks.CHEST.getDefaultState()
				.with(ChestBlock.FACING, Direction.NORTH)
				.with(ChestBlock.CHEST_TYPE, ChestType.LEFT);
		BlockState east = Blocks.CHEST.getDefaultState()
				.with(ChestBlock.FACING, Direction.NORTH)
				.with(ChestBlock.CHEST_TYPE, ChestType.RIGHT);
		place(x, y, z, west);
		place(x + 1, y, z, east);
		// Neighbor updates triggered by placing the second half can rewrite CHEST_TYPE; force
		// the final explicit states once both halves exist.
		world.setBlockState(pos(x, y, z), west, Block.NOTIFY_ALL);
		world.setBlockState(pos(x + 1, y, z), east, Block.NOTIFY_ALL);
	}

	NbtCompound inventoryNbt(NbtCompound nbt, SlotStack... slots) {
		NbtList list = new NbtList();
		for (SlotStack slotStack : slots) {
			if (slotStack.stack().isEmpty()) {
				continue;
			}
			NbtCompound c = new NbtCompound();
			c.putByte("Slot", (byte) slotStack.slot());
			slotStack.stack().writeNbt(c);
			list.add(c);
		}
		if (!list.isEmpty()) {
			nbt.put("Items", list);
		}
		return nbt;
	}

	void configureHopper(int x, int y, int z, int cooldown, SlotStack... slots) {
		NbtCompound nbt = inventoryNbt(new NbtCompound(), slots);
		nbt.putInt("TransferCooldown", cooldown);
		blockEntity(x, y, z).readNbt(nbt);
	}

	void configureFurnace(int x, int y, int z, int burnTime, int cookTime, int cookTimeTotal,
			SlotStack... slots) {
		NbtCompound nbt = inventoryNbt(new NbtCompound(), slots);
		nbt.putShort("BurnTime", (short) burnTime);
		nbt.putShort("CookTime", (short) cookTime);
		nbt.putShort("CookTimeTotal", (short) cookTimeTotal);
		blockEntity(x, y, z).readNbt(nbt);
		BlockPos p = pos(x, y, z);
		BlockState state = world.getBlockState(p);
		world.setBlockState(p, state.with(AbstractFurnaceBlock.LIT, burnTime > 0), Block.NOTIFY_ALL);
	}

	void configureBrewingStand(int x, int y, int z, int brewTime, int fuel, SlotStack... slots) {
		NbtCompound nbt = inventoryNbt(new NbtCompound(), slots);
		nbt.putShort("BrewTime", (short) brewTime);
		nbt.putByte("Fuel", (byte) fuel);
		blockEntity(x, y, z).readNbt(nbt);
		BlockPos p = pos(x, y, z);
		BlockState state = world.getBlockState(p);
		for (int i = 0; i < BrewingStandBlock.BOTTLE_PROPERTIES.length; i++) {
			state = state.with(BrewingStandBlock.BOTTLE_PROPERTIES[i],
					!((BrewingStandBlockEntity) blockEntity(x, y, z)).getStack(i).isEmpty());
		}
		world.setBlockState(p, state, Block.NOTIFY_ALL);
	}

	void configureContainer(int x, int y, int z, SlotStack... slots) {
		NbtCompound nbt = inventoryNbt(new NbtCompound(), slots);
		blockEntity(x, y, z).readNbt(nbt);
	}

	void configureLootTable(int x, int y, int z, String lootTable) {
		NbtCompound nbt = new NbtCompound();
		nbt.putString("LootTable", lootTable);
		nbt.putLong("LootTableSeed", 0L);
		blockEntity(x, y, z).readNbt(nbt);
	}

	BlockEntity blockEntity(int x, int y, int z) {
		BlockEntity be = world.getBlockEntity(pos(x, y, z));
		if (be == null) {
			throw new IllegalStateException("Expected block entity at " + pos(x, y, z));
		}
		return be;
	}

	HopperBlockEntity hopper(int x, int y, int z) {
		return (HopperBlockEntity) blockEntity(x, y, z);
	}

	BrewingStandBlockEntity brewingStand(int x, int y, int z) {
		return (BrewingStandBlockEntity) blockEntity(x, y, z);
	}

	static ItemStack waterBottle(int count) {
		ItemStack stack = new ItemStack(Items.POTION, count);
		PotionUtil.setPotion(stack, Potions.WATER);
		return stack;
	}

	static SlotStack ss(int slot, ItemStack stack) {
		return new SlotStack(slot, stack);
	}

	static SlotStack ss(int slot, net.minecraft.item.Item item, int count) {
		return new SlotStack(slot, new ItemStack(item, count));
	}

	static void addAll(List<SlotStack> list, SlotStack... items) {
		for (SlotStack item : items) {
			list.add(item);
		}
	}
}
