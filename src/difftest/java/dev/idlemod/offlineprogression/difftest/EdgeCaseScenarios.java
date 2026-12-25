package dev.idlemod.offlineprogression.difftest;

import dev.idlemod.offlineprogression.ChunkLedger;
import dev.idlemod.offlineprogression.OfflineProgression;
import dev.idlemod.offlineprogression.difftest.DiffTestRunner.Delta;
import dev.idlemod.offlineprogression.difftest.DiffTestRunner.Expect;
import dev.idlemod.offlineprogression.mixin.HopperBlockEntityAccessor;
import net.minecraft.block.Block;
import net.minecraft.block.Blocks;
import net.minecraft.block.enums.ChestType;
import net.minecraft.block.ChestBlock;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.entity.ItemEntity;
import net.minecraft.entity.vehicle.ChestMinecartEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.Direction;
import net.minecraft.world.chunk.ChunkStatus;
import net.minecraft.world.chunk.WorldChunk;

import java.util.Map;

import static dev.idlemod.offlineprogression.difftest.ScenarioBuilder.ss;

/**
 * Fail-closed, epoch, replacement, cross-chunk, entity, loot-table and ledger persistence tests.
 */
final class EdgeCaseScenarios {
	private static final String VERSION_KEY = "offlineprogression:ledger_version";

	private EdgeCaseScenarios() {
	}

	static void runAll(DiffTestRunner r) {
		r.test("edge_legacy_incomplete_epoch_rejects_connected", () -> {
			r.cleanupPair();
			ScenarioBuilder b = r.newReplayBuilder();
			buildActiveFurnaceHoppersChest(b);
			r.freshReplayEpoch(e -> e.setEpochComplete(false));
			Map<String, String> before = r.snapshotReplay();
			Delta d = r.replayTicks(150);
			DiffTestRunner.assertExpect("legacy connected", Expect.rejected(150), d);
			DiffTestRunner.assertSnapshotsEqual("legacy connected unchanged", before, r.snapshotReplay());
			DiffTestRunner.check(countItem(b, 2, 1, 2, Items.RAW_IRON) == 2, "furnace not partially replayed");
			DiffTestRunner.check(countItem(b, 2, 0, 1, Items.IRON_INGOT) == 0, "chest untouched");
			r.cleanupPair();
		});

		r.test("edge_legacy_incomplete_epoch_allows_isolated_furnace", () -> {
			r.cleanupPair();
			ScenarioBuilder refB = r.newRefBuilder();
			ScenarioBuilder repB = r.newReplayBuilder();
			for (ScenarioBuilder b : new ScenarioBuilder[]{refB, repB}) {
				b.placeFurnace(2, 0, 2);
				b.configureFurnace(2, 0, 2, 200, 190, 200,
						ss(0, Items.RAW_IRON, 1), ss(1, Items.COAL, 1));
			}
			long baseTime = r.world().getTime();
			r.tickReference(r.refPos(), baseTime, 120);
			Map<String, String> refAfter = r.snapshotRef();
			r.freshReplayEpoch(e -> e.setEpochComplete(false));
			Delta d = r.replayTicks(120);
			DiffTestRunner.assertExpect("legacy isolated furnace", Expect.active(120), d);
			DiffTestRunner.assertSnapshotsEqual("legacy isolated furnace", refAfter, r.snapshotReplay());
			DiffTestRunner.check(countItem(repB, 2, 0, 2, Items.IRON_INGOT) == 1, "furnace smelted ingot");
			r.cleanupPair();
		});

		r.test("edge_ledger_schema_roundtrip_and_dirty_tracking", () -> {
			r.cleanupPair();
			r.clearProduction();
			long now = OfflineProgression.CLOCK.now();
			long offset = OfflineProgression.CLOCK.offset();
			Identifier hopperId = Identifier.tryParse("minecraft:hopper");
			Identifier furnaceId = Identifier.tryParse("minecraft:furnace");
			ChunkLedger.EpochEntry[] epoch = new ChunkLedger.EpochEntry[]{
					new ChunkLedger.EpochEntry(100L, hopperId),
					new ChunkLedger.EpochEntry(200L, furnaceId)
			};

			// Complete schema-3 epoch round trip.
			ChunkPos p1 = new ChunkPos(500, 500);
			ChunkLedger.Entry e1 = OfflineProgression.LEDGER.getOrCreate(r.world(), p1);
			e1.setStamp(now);
			e1.setOffsetSeen(offset);
			e1.setEpoch(epoch);
			e1.setEpochComplete(true);
			NbtCompound tag1 = new NbtCompound();
			OfflineProgression.LEDGER.writeStamp(r.world(), p1, tag1);
			DiffTestRunner.checkEquals(3, tag1.getInt(VERSION_KEY), "complete epoch writes schema 3");
			DiffTestRunner.check(tag1.contains(OfflineProgression.EPOCH_KEY), "non-empty epoch persisted");
			OfflineProgression.LEDGER.clear();
			OfflineProgression.LEDGER.readStamp(r.world(), p1, tag1);
			ChunkLedger.Entry read1 = OfflineProgression.LEDGER.get(r.world().getRegistryKey(), p1);
			DiffTestRunner.check(read1 != null, "read entry exists");
			DiffTestRunner.check(read1.epochComplete(), "schema-3 epoch read as complete");
			DiffTestRunner.check(read1.epoch() != null && read1.epoch().length == 2, "epoch entries round-tripped");
			DiffTestRunner.checkEquals(epoch[0], read1.epoch()[0], "epoch entry 0");
			DiffTestRunner.checkEquals(epoch[1], read1.epoch()[1], "epoch entry 1");
			DiffTestRunner.checkEquals(now, read1.stamp(), "stamp round-tripped");
			DiffTestRunner.checkEquals(offset, read1.offsetSeen(), "offsetSeen round-tripped");

			// Incomplete legacy epoch must be written as version 2 and read back incomplete.
			ChunkPos p2 = new ChunkPos(501, 500);
			ChunkLedger.Entry e2 = OfflineProgression.LEDGER.getOrCreate(r.world(), p2);
			e2.setStamp(now);
			e2.setOffsetSeen(offset);
			e2.setEpoch(epoch);
			e2.setEpochComplete(false);
			NbtCompound tag2 = new NbtCompound();
			OfflineProgression.LEDGER.writeStamp(r.world(), p2, tag2);
			DiffTestRunner.checkEquals(2, tag2.getInt(VERSION_KEY), "incomplete epoch writes schema 2");
			DiffTestRunner.check(tag2.contains(OfflineProgression.EPOCH_KEY), "legacy epoch list persisted");
			OfflineProgression.LEDGER.clear();
			OfflineProgression.LEDGER.readStamp(r.world(), p2, tag2);
			ChunkLedger.Entry read2 = OfflineProgression.LEDGER.get(r.world().getRegistryKey(), p2);
			DiffTestRunner.check(read2 != null && !read2.epochComplete(), "schema-2 epoch read as incomplete");
			DiffTestRunner.check(read2.epoch() != null && read2.epoch().length == 2, "legacy epoch entries read");

			// Complete empty epoch round trip (no epoch key persisted, still schema 3).
			ChunkPos p3 = new ChunkPos(502, 500);
			ChunkLedger.Entry e3 = OfflineProgression.LEDGER.getOrCreate(r.world(), p3);
			e3.setStamp(now);
			e3.setOffsetSeen(offset);
			e3.setEpoch(new ChunkLedger.EpochEntry[0]);
			e3.setEpochComplete(true);
			NbtCompound tag3 = new NbtCompound();
			OfflineProgression.LEDGER.writeStamp(r.world(), p3, tag3);
			DiffTestRunner.checkEquals(3, tag3.getInt(VERSION_KEY), "empty complete epoch writes schema 3");
			DiffTestRunner.check(!tag3.contains(OfflineProgression.EPOCH_KEY), "empty epoch key removed");
			OfflineProgression.LEDGER.clear();
			OfflineProgression.LEDGER.readStamp(r.world(), p3, tag3);
			ChunkLedger.Entry read3 = OfflineProgression.LEDGER.get(r.world().getRegistryKey(), p3);
			DiffTestRunner.check(read3 != null && read3.epochComplete(), "schema-3 empty epoch complete");
			DiffTestRunner.check(read3.epoch() != null && read3.epoch().length == 0, "schema-3 empty epoch read empty");

			// Unknown newer schema fails closed and counts corrupt read.
			ChunkPos p4 = new ChunkPos(503, 500);
			NbtCompound tag4 = new NbtCompound();
			tag4.putInt(VERSION_KEY, 99);
			tag4.putLong(OfflineProgression.STAMP_KEY, 1234L);
			tag4.putLong(OfflineProgression.OFFSET_SEEN_KEY, 5L);
			long corruptBefore = OfflineProgression.DIAG.ledgerCorruptReads.get();
			OfflineProgression.LEDGER.clear();
			OfflineProgression.LEDGER.readStamp(r.world(), p4, tag4);
			DiffTestRunner.checkEquals(corruptBefore + 1, OfflineProgression.DIAG.ledgerCorruptReads.get(),
					"newer schema counted as corrupt read");
			ChunkLedger.Entry read4 = OfflineProgression.LEDGER.get(r.world().getRegistryKey(), p4);
			DiffTestRunner.check(read4 != null && !read4.epochComplete(), "corrupt ledger incomplete");
			DiffTestRunner.check(read4.epoch() != null && read4.epoch().length == 0, "corrupt ledger empty epoch");
			DiffTestRunner.check(read4.stamp() == 0L && read4.offsetSeen() == -1L, "corrupt ledger baselined");

			// Dirty-only saving behavior on the replay chunk (empty volume).
			OfflineProgression.LEDGER.clear();
			OfflineProgression.CATCHUP.clear();
			WorldChunk rc = (WorldChunk) r.world().getChunk(r.repPos().x, r.repPos().z, ChunkStatus.FULL, false);
			OfflineProgression.LEDGER.onChunkLoad(r.world(), rc);
			DiffTestRunner.checkEquals(0, OfflineProgression.LEDGER.dirtyCount(r.world().getRegistryKey()),
					"onChunkLoad baseline does not mark ledger dirty");
			OfflineProgression.CATCHUP.captureEpoch(r.world(), rc);
			DiffTestRunner.checkEquals(0, OfflineProgression.LEDGER.dirtyCount(r.world().getRegistryKey()),
					"empty epoch capture does not mark ledger dirty");
			ChunkLedger.Entry re = OfflineProgression.LEDGER.get(r.world().getRegistryKey(), r.repPos());
			DiffTestRunner.check(re != null && re.epochComplete() && re.epoch() != null && re.epoch().length == 0,
					"empty chunk epoch captured complete/empty");
			re.setStamp(OfflineProgression.CLOCK.now() - 10L);
			long stampBefore = re.stamp();
			OfflineProgression.LEDGER.onWorldTick(r.world());
			DiffTestRunner.check(re.stamp() > stampBefore, "live tick advances stamp");
			DiffTestRunner.checkEquals(0, OfflineProgression.LEDGER.dirtyCount(r.world().getRegistryKey()),
					"live tick stamp change does not mark ledger dirty");
			OfflineProgression.LEDGER.markLedgerDirty(r.world(), re);
			DiffTestRunner.check(OfflineProgression.LEDGER.dirtyCount(r.world().getRegistryKey()) >= 1,
					"markLedgerDirty adds entry to dirty set");
			long marksBefore = OfflineProgression.DIAG.ledgerDirtyMarks.get();
			OfflineProgression.LEDGER.markDirtyLedgers(r.server());
			DiffTestRunner.check(OfflineProgression.DIAG.ledgerDirtyMarks.get() > marksBefore,
					"markDirtyLedgers marks ledger-dirty chunk");
			DiffTestRunner.checkEquals(0, OfflineProgression.LEDGER.dirtyCount(r.world().getRegistryKey()),
					"markDirtyLedgers drains dirty set");
			NbtCompound tag = new NbtCompound();
			OfflineProgression.LEDGER.writeStamp(r.world(), r.repPos(), tag);
			DiffTestRunner.checkEquals(3, tag.getInt(VERSION_KEY), "written ledger schema 3");
			r.clearProduction();
			r.cleanupPair();
		});

		r.test("edge_unsupported_tickable_beacon_rejects_chunk", () -> {
			r.cleanupPair();
			ScenarioBuilder b = r.newReplayBuilder();
			b.placeFurnace(2, 0, 2);
			b.configureFurnace(2, 0, 2, 200, 190, 200,
					ss(0, Items.RAW_IRON, 1), ss(1, Items.COAL, 1));
			b.place(8, 0, 2, Blocks.BEACON.getDefaultState());
			r.freshReplayEpoch(null);
			Map<String, String> before = r.snapshotReplay();
			Delta d = r.replayTicks(150);
			DiffTestRunner.assertExpect("beacon rejected", Expect.rejected(150), d);
			DiffTestRunner.assertSnapshotsEqual("beacon rejected unchanged", before, r.snapshotReplay());
			DiffTestRunner.check(countItem(b, 2, 0, 2, Items.RAW_IRON) == 1, "furnace not partially replayed");
			r.cleanupPair();
		});

		r.test("edge_unsupported_inventory_endpoint_shulker_rejects", () -> {
			r.cleanupPair();
			ScenarioBuilder b = r.newReplayBuilder();
			b.placeHopper(2, 0, 2, Direction.EAST);
			b.place(3, 0, 2, Blocks.WHITE_SHULKER_BOX.getDefaultState());
			b.configureHopper(2, 0, 2, 0, ss(0, Items.STONE, 1));
			r.freshReplayEpoch(null);
			Map<String, String> before = r.snapshotReplay();
			Delta d = r.replayTicks(100);
			DiffTestRunner.assertExpect("shulker rejected", Expect.rejected(100), d);
			DiffTestRunner.assertSnapshotsEqual("shulker rejected unchanged", before, r.snapshotReplay());
			DiffTestRunner.check(countItem(b, 2, 0, 2, Items.STONE) == 1, "hopper kept stone");
			r.cleanupPair();
		});

		r.test("edge_boundary_hopper_facing_air_is_local", () -> {
			r.cleanupPair();
			ChunkPos east = new ChunkPos(r.repPos().x + 1, r.repPos().z);
			r.cleanChunk(east);
			ScenarioBuilder b = r.newReplayBuilder();
			b.placeFurnace(2, 0, 2);
			b.configureFurnace(2, 0, 2, 200, 190, 200,
					ss(0, Items.RAW_IRON, 1), ss(1, Items.COAL, 1));
			b.placeHopper(13, 0, 2, Direction.EAST);
			b.configureHopper(13, 0, 2, 0, ss(0, Items.STONE, 1));
			r.freshReplayEpoch(null);
			Delta d = r.replayTicks(100);
			DiffTestRunner.assertExpect("boundary hopper into air is local", Expect.active(100), d);
			DiffTestRunner.check(countItem(b, 2, 0, 2, Items.IRON_INGOT) == 1, "furnace smelted ingot");
			DiffTestRunner.check(countItem(b, 13, 0, 2, Items.STONE) == 1, "boundary hopper kept stone");
			r.cleanChunk(east);
			r.cleanupPair();
		});

		r.test("edge_cross_chunk_double_chest_accepts", () -> {
			r.cleanupPair();
			ChunkPos east = new ChunkPos(r.repPos().x + 1, r.repPos().z);
			r.cleanChunk(east);
			ScenarioBuilder b = r.newReplayBuilder();
			b.placeHopper(12, 0, 2, Direction.EAST);
			b.configureHopper(12, 0, 2, 0, ss(0, Items.STONE, 1));
			var west = Blocks.CHEST.getDefaultState().with(ChestBlock.FACING, Direction.NORTH)
					.with(ChestBlock.CHEST_TYPE, ChestType.LEFT);
			var right = Blocks.CHEST.getDefaultState().with(ChestBlock.FACING, Direction.NORTH)
					.with(ChestBlock.CHEST_TYPE, ChestType.RIGHT);
			b.place(13, 0, 2, west);
			b.place(14, 0, 2, right);
			b.place(13, 0, 2, west);
			b.place(14, 0, 2, right);
			r.freshReplayEpoch(null);
			Map<String, String> before = r.snapshotReplay();
			Delta d = r.replayTicks(100);
			DiffTestRunner.assertExpect("cross-chunk double chest accepted", Expect.active(100), d);
			DiffTestRunner.check(!before.equals(r.snapshotReplay()), "double chest state changed");
			DiffTestRunner.check(countItem(b, 12, 0, 2, Items.STONE) == 0, "hopper emptied stone");
			DiffTestRunner.check(countItem(b, 13, 0, 2, Items.STONE)
					+ countItem(b, 14, 0, 2, Items.STONE) == 1, "double chest received stone");
			r.cleanChunk(east);
			r.cleanupPair();
		});

		r.test("edge_boundary_reverse_hopper_is_local", () -> {
			r.cleanupPair();
			ChunkPos east = new ChunkPos(r.repPos().x + 1, r.repPos().z);
			r.cleanChunk(east);
			ScenarioBuilder b = r.newReplayBuilder();
			b.placeFurnace(2, 0, 2);
			b.configureFurnace(2, 0, 2, 200, 190, 200,
					ss(0, Items.RAW_IRON, 1), ss(1, Items.COAL, 1));
			b.placeHopper(14, 0, 2, Direction.WEST);
			b.configureHopper(14, 0, 2, 0, ss(0, Items.STONE, 1));
			r.freshReplayEpoch(null);
			Delta d = r.replayTicks(100);
			DiffTestRunner.assertExpect("boundary reverse hopper into air is local", Expect.active(100), d);
			DiffTestRunner.check(countItem(b, 2, 0, 2, Items.IRON_INGOT) == 1, "furnace smelted ingot");
			DiffTestRunner.check(countItem(b, 14, 0, 2, Items.STONE) == 1, "boundary hopper kept stone");
			r.cleanChunk(east);
			r.cleanupPair();
		});

		r.test("edge_entity_inventory_chest_minecart_rejects", () -> {
			r.cleanupPair();
			ScenarioBuilder b = r.newReplayBuilder();
			b.placeHopper(2, 0, 2, Direction.EAST);
			b.configureHopper(2, 0, 2, 0, ss(0, Items.DIRT, 1));
			BlockPos target = b.pos(3, 0, 2);
			ChestMinecartEntity cart = new ChestMinecartEntity(r.world(),
					target.getX() + 0.5, target.getY() + 0.5, target.getZ() + 0.5);
			cart.setStack(0, new ItemStack(Items.STONE, 1));
			r.world().spawnEntity(cart);
			r.freshReplayEpoch(null);
			Map<String, String> before = r.snapshotReplay();
			Delta d = r.replayTicks(100);
			DiffTestRunner.assertExpect("entity output inventory", Expect.rejected(100), d);
			DiffTestRunner.assertSnapshotsEqual("entity output unchanged", before, r.snapshotReplay());
			DiffTestRunner.check(countItem(b, 2, 0, 2, Items.DIRT) == 1, "hopper kept dirt");
			DiffTestRunner.check(cart.getStack(0).isOf(Items.STONE) && cart.getStack(0).getCount() == 1,
					"minecart inventory untouched");
			r.cleanupPair();
		});

		r.test("edge_entity_inventory_above_hopper_rejects", () -> {
			r.cleanupPair();
			ScenarioBuilder b = r.newReplayBuilder();
			b.placeHopper(2, 0, 2, Direction.EAST);
			b.placeChest(3, 0, 2, Direction.WEST);
			b.configureHopper(2, 0, 2, 0, ss(0, Items.DIRT, 1));
			BlockPos above = b.pos(2, 1, 2);
			ChestMinecartEntity cart = new ChestMinecartEntity(r.world(),
					above.getX() + 0.5, above.getY() + 0.5, above.getZ() + 0.5);
			cart.setStack(0, new ItemStack(Items.STONE, 1));
			r.world().spawnEntity(cart);
			r.freshReplayEpoch(null);
			Map<String, String> before = r.snapshotReplay();
			Delta d = r.replayTicks(100);
			DiffTestRunner.assertExpect("entity input inventory", Expect.rejected(100), d);
			DiffTestRunner.assertSnapshotsEqual("entity input unchanged", before, r.snapshotReplay());
			DiffTestRunner.check(countItem(b, 2, 0, 2, Items.DIRT) == 1, "hopper kept dirt");
			DiffTestRunner.check(countItem(b, 3, 0, 2, Items.STONE) == 0, "chest untouched");
			r.cleanupPair();
		});

		r.test("edge_item_entity_in_input_area_rejects", () -> {
			r.cleanupPair();
			ScenarioBuilder b = r.newReplayBuilder();
			b.placeHopper(2, 0, 2, Direction.EAST);
			b.placeChest(3, 0, 2, Direction.WEST);
			b.configureHopper(2, 0, 2, 0);
			BlockPos above = b.pos(2, 1, 2);
			ItemEntity item = new ItemEntity(r.world(), above.getX() + 0.5, above.getY() + 0.3,
					above.getZ() + 0.5, new ItemStack(Items.STONE, 1));
			item.setVelocity(0.0, 0.0, 0.0);
			r.world().spawnEntity(item);
			r.freshReplayEpoch(null);
			Map<String, String> before = r.snapshotReplay();
			Delta d = r.replayTicks(100);
			DiffTestRunner.assertExpect("item entity input", Expect.rejected(100), d);
			DiffTestRunner.assertSnapshotsEqual("item entity input unchanged", before, r.snapshotReplay());
			DiffTestRunner.check(countItem(b, 3, 0, 2, Items.STONE) == 0, "chest untouched");
			r.cleanupPair();
		});

		r.test("edge_loot_table_chest_rejects", () -> {
			r.cleanupPair();
			ScenarioBuilder b = r.newReplayBuilder();
			b.placeHopper(2, 0, 2, Direction.EAST);
			b.placeChest(3, 0, 2, Direction.WEST);
			b.configureHopper(2, 0, 2, 0, ss(0, Items.DIRT, 1));
			b.configureLootTable(3, 0, 2, "minecraft:chests/simple_dungeon");
			r.freshReplayEpoch(null);
			Map<String, String> before = r.snapshotReplay();
			Delta d = r.replayTicks(100);
			DiffTestRunner.assertExpect("loot table chest", Expect.rejected(100), d);
			DiffTestRunner.assertSnapshotsEqual("loot table chest unchanged", before, r.snapshotReplay());
			DiffTestRunner.check(countItem(b, 2, 0, 2, Items.DIRT) == 1, "hopper kept dirt");
			r.cleanupPair();
		});

		r.test("edge_loot_table_barrel_rejects", () -> {
			r.cleanupPair();
			ScenarioBuilder b = r.newReplayBuilder();
			b.placeHopper(2, 0, 2, Direction.EAST);
			b.placeBarrel(3, 0, 2);
			b.configureHopper(2, 0, 2, 0, ss(0, Items.DIRT, 1));
			b.configureLootTable(3, 0, 2, "minecraft:chests/simple_dungeon");
			r.freshReplayEpoch(null);
			Map<String, String> before = r.snapshotReplay();
			Delta d = r.replayTicks(100);
			DiffTestRunner.assertExpect("loot table barrel", Expect.rejected(100), d);
			DiffTestRunner.assertSnapshotsEqual("loot table barrel unchanged", before, r.snapshotReplay());
			DiffTestRunner.check(countItem(b, 2, 0, 2, Items.DIRT) == 1, "hopper kept dirt");
			r.cleanupPair();
		});

		r.test("edge_loot_table_hopper_rejects", () -> {
			r.cleanupPair();
			ScenarioBuilder b = r.newReplayBuilder();
			b.placeHopper(2, 0, 2, Direction.EAST);
			b.placeChest(3, 0, 2, Direction.WEST);
			b.configureHopper(2, 0, 2, 0, ss(0, Items.DIRT, 1));
			b.configureLootTable(2, 0, 2, "minecraft:chests/simple_dungeon");
			r.freshReplayEpoch(null);
			Map<String, String> before = r.snapshotReplay();
			Delta d = r.replayTicks(100);
			DiffTestRunner.assertExpect("loot table hopper", Expect.rejected(100), d);
			DiffTestRunner.assertSnapshotsEqual("loot table hopper unchanged", before, r.snapshotReplay());
			r.cleanupPair();
		});

		r.test("edge_new_container_after_epoch_rejects", () -> {
			r.cleanupPair();
			ScenarioBuilder b = r.newReplayBuilder();
			b.placeFurnace(2, 1, 2);
			b.configureFurnace(2, 1, 2, 200, 190, 200,
					ss(0, Items.RAW_IRON, 2), ss(1, Items.COAL, 1));
			b.placeHopper(2, 0, 2, Direction.NORTH);
			b.configureHopper(2, 0, 2, 0);
			r.freshReplayEpoch(e -> {
				ScenarioBuilder after = r.newReplayBuilder();
				after.placeChest(2, 0, 1, Direction.NORTH);
			});
			Map<String, String> before = r.snapshotReplay();
			Delta d = r.replayTicks(150);
			DiffTestRunner.assertExpect("new container after epoch", Expect.rejected(150), d);
			DiffTestRunner.assertSnapshotsEqual("new container after epoch unchanged", before, r.snapshotReplay());
			DiffTestRunner.check(countItem(b, 2, 1, 2, Items.RAW_IRON) == 2, "furnace not replayed");
			DiffTestRunner.check(countItem(b, 2, 0, 1, Items.IRON_INGOT) == 0, "new chest stayed empty");
			r.cleanupPair();
		});

		r.test("edge_new_machine_after_epoch_skipped_other_replays", () -> {
			r.cleanupPair();
			ScenarioBuilder b = r.newReplayBuilder();
			b.placeFurnace(2, 0, 2);
			b.configureFurnace(2, 0, 2, 200, 190, 200,
					ss(0, Items.RAW_IRON, 1), ss(1, Items.COAL, 1));
			r.freshReplayEpoch(e -> {
				ScenarioBuilder after = r.newReplayBuilder();
				after.placeFurnace(6, 0, 2);
				after.configureFurnace(6, 0, 2, 200, 190, 200,
						ss(0, Items.RAW_IRON, 1), ss(1, Items.COAL, 1));
				after.placeChest(9, 0, 2, Direction.NORTH);
			});
			Map<String, String> before = r.snapshotReplay();
			Delta d = r.replayTicks(100);
			DiffTestRunner.assertExpect("new machine skipped", Expect.active(100), d);
			DiffTestRunner.check(!before.equals(r.snapshotReplay()), "epoch furnace changed state");
			DiffTestRunner.check(countItem(b, 2, 0, 2, Items.IRON_INGOT) == 1, "epoch furnace smelted");
			DiffTestRunner.check(countItem(b, 6, 0, 2, Items.RAW_IRON) == 1, "new furnace untouched");
			DiffTestRunner.check(countItem(b, 6, 0, 2, Items.IRON_INGOT) == 0, "new furnace produced nothing");
			DiffTestRunner.check(countItem(b, 9, 0, 2, Items.IRON_INGOT) == 0, "new chest untouched");
			r.cleanupPair();
		});

		r.test("edge_replaced_furnace_with_smoker_isolated_forfeits", () -> {
			r.cleanupPair();
			ScenarioBuilder b = r.newReplayBuilder();
			b.placeFurnace(2, 0, 2);
			b.configureFurnace(2, 0, 2, 200, 190, 200,
					ss(0, Items.RAW_IRON, 1), ss(1, Items.COAL, 1));
			r.freshReplayEpoch(e -> {
				ScenarioBuilder after = r.newReplayBuilder();
				after.placeSmoker(2, 0, 2);
				after.configureFurnace(2, 0, 2, 200, 190, 200,
						ss(0, Items.RAW_IRON, 1), ss(1, Items.COAL, 1));
			});
			Map<String, String> before = r.snapshotReplay();
			Delta d = r.replayTicks(100);
			DiffTestRunner.assertExpect("replaced isolated", Expect.forfeited(100), d);
			DiffTestRunner.assertSnapshotsEqual("replaced isolated unchanged", before, r.snapshotReplay());
			DiffTestRunner.check(countItem(b, 2, 0, 2, Items.RAW_IRON) == 1, "smoker untouched");
			DiffTestRunner.check(countItem(b, 2, 0, 2, Items.IRON_INGOT) == 0, "smoker produced nothing");
			r.cleanupPair();
		});

		r.test("edge_replaced_furnace_with_smoker_connected_rejects", () -> {
			r.cleanupPair();
			ScenarioBuilder b = r.newReplayBuilder();
			b.placeFurnace(2, 1, 2);
			b.configureFurnace(2, 1, 2, 200, 190, 200,
					ss(0, Items.RAW_IRON, 2), ss(1, Items.COAL, 1));
			b.placeHopper(2, 0, 2, Direction.NORTH);
			b.configureHopper(2, 0, 2, 0);
			b.placeChest(2, 0, 1, Direction.NORTH);
			r.freshReplayEpoch(e -> {
				ScenarioBuilder after = r.newReplayBuilder();
				after.placeSmoker(2, 1, 2);
				after.configureFurnace(2, 1, 2, 200, 190, 200,
						ss(0, Items.RAW_IRON, 2), ss(1, Items.COAL, 1));
			});
			Map<String, String> before = r.snapshotReplay();
			Delta d = r.replayTicks(150);
			DiffTestRunner.assertExpect("replaced connected", Expect.rejected(150), d);
			DiffTestRunner.assertSnapshotsEqual("replaced connected unchanged", before, r.snapshotReplay());
			DiffTestRunner.check(countItem(b, 2, 1, 2, Items.RAW_IRON) == 2, "smoker untouched");
			DiffTestRunner.check(countItem(b, 2, 0, 1, Items.IRON_INGOT) == 0, "chest untouched");
			r.cleanupPair();
		});

		r.test("edge_partial_replay_ledger_persists_and_resumes_after_restart", () -> {
			r.cleanupPair();
			ScenarioBuilder refB = r.newRefBuilder();
			ScenarioBuilder repB = r.newReplayBuilder();
			for (ScenarioBuilder b : new ScenarioBuilder[]{refB, repB}) {
				b.placeChest(2, 0, 1, Direction.NORTH);
				b.placeFurnace(2, 1, 2);
				b.placeHopper(2, 0, 2, Direction.NORTH);
				b.configureFurnace(2, 1, 2, 0, 0, 200,
						ss(0, Items.RAW_IRON, 3), ss(1, Items.COAL, 1));
				b.configureHopper(2, 0, 2, 0);
			}
			long baseTime = r.world().getTime();
			r.tickReference(r.refPos(), baseTime, 400);
			Map<String, String> refAfter = r.snapshotRef();

			r.freshReplayEpoch(null);
			ChunkLedger.Entry beforeCrash = OfflineProgression.LEDGER.getOrCreate(r.world(), r.repPos());
			long seenBefore = beforeCrash.offsetSeen();
			long ticks = 400L;
			DiffTestRunner.checkEquals(ticks, OfflineProgression.CLOCK.addTicks(ticks),
					"added 400 synthetic ticks");
			Delta before = r.captureDiag();
			OfflineProgression.CATCHUP.enqueue(r.world(), r.repPos());
			long first = OfflineProgression.CATCHUP.drain(r.world(), 128L, 5_000_000_000L);
			DiffTestRunner.checkEquals(128L, first, "first drain paid one batch");
			Delta afterFirst = r.captureDiag();
			DiffTestRunner.assertExpect("partial replay batch",
					new Expect(128, 0, 0, 0, 0, 0), afterFirst.minus(before));
			DiffTestRunner.checkEquals(seenBefore + 128L, beforeCrash.offsetSeen(),
					"ledger recorded partial payment");
			DiffTestRunner.checkEquals(1, OfflineProgression.CATCHUP.queuedCount(r.world().getRegistryKey()),
					"chunk still queued after partial drain");

			// Persist the ledger as chunk NBT would, then simulate process loss: drop all
			// in-memory ledger/queue state and reload from the persisted tag.
			NbtCompound saved = new NbtCompound();
			OfflineProgression.LEDGER.writeStamp(r.world(), r.repPos(), saved);
			DiffTestRunner.checkEquals(3, saved.getInt(VERSION_KEY), "persisted ledger schema 3");
			DiffTestRunner.checkEquals(seenBefore + 128L, saved.getLong(OfflineProgression.OFFSET_SEEN_KEY),
					"persisted offsetSeen");
			long expectedSeen = seenBefore + 128L;
			OfflineProgression.LEDGER.clear();
			OfflineProgression.CATCHUP.clear();
			OfflineProgression.LEDGER.readStamp(r.world(), r.repPos(), saved);
			WorldChunk repChunk = (WorldChunk) r.world().getChunk(r.repPos().x, r.repPos().z,
					ChunkStatus.FULL, false);
			OfflineProgression.LEDGER.onChunkLoad(r.world(), repChunk);
			OfflineProgression.CATCHUP.captureEpoch(r.world(), repChunk);
			ChunkLedger.Entry reloaded = OfflineProgression.LEDGER.getOrCreate(r.world(), r.repPos());
			DiffTestRunner.checkEquals(expectedSeen, reloaded.offsetSeen(),
					"reloaded ledger keeps paid progress");
			DiffTestRunner.check(reloaded.epochComplete(), "reloaded epoch complete");
			OfflineProgression.CATCHUP.enqueue(r.world(), r.repPos());
			long second = 0L;
			for (int i = 0; i < 64; i++) {
				if (OfflineProgression.CATCHUP.queuedCount(r.world().getRegistryKey()) == 0L) {
					break;
				}
				second += OfflineProgression.CATCHUP.drain(r.world(), 100_000L, 5_000_000_000L);
			}
			DiffTestRunner.checkEquals(0, OfflineProgression.CATCHUP.queuedCount(r.world().getRegistryKey()),
					"queue drained after restart");
			DiffTestRunner.checkEquals(272L, second, "second session paid remaining ticks only");
			DiffTestRunner.assertExpect("resume after restart", new Expect(272, 0, 0, 0, 0, 0),
					r.captureDiag().minus(afterFirst));
			DiffTestRunner.assertSnapshotsEqual("partial replay resumed", refAfter, r.snapshotReplay());
			r.assertReplayHoppersNormalized("partial replay resumed");
			r.cleanupPair();
		});

		r.test("regression_isolated_furnace_replay", () -> {
			differentialIsolated(r, "regression_isolated_furnace_replay", 500, b -> {
				b.placeFurnace(2, 0, 2);
				b.configureFurnace(2, 0, 2, 0, 0, 200,
						ss(0, Items.RAW_IRON, 3), ss(1, Items.COAL, 1));
			});
		});

		r.test("regression_isolated_smoker_replay", () -> {
			differentialIsolated(r, "regression_isolated_smoker_replay", 300, b -> {
				b.placeSmoker(2, 0, 2);
				b.configureFurnace(2, 0, 2, 0, 0, 100,
						ss(0, Items.COD, 2), ss(1, Items.COAL, 1));
			});
		});

		r.test("regression_isolated_blast_furnace_replay", () -> {
			differentialIsolated(r, "regression_isolated_blast_furnace_replay", 300, b -> {
				b.placeBlastFurnace(2, 0, 2);
				b.configureFurnace(2, 0, 2, 0, 0, 100,
						ss(0, Items.RAW_IRON, 2), ss(1, Items.COAL, 1));
			});
		});

		r.test("regression_isolated_brewing_stand_replay", () -> {
			differentialIsolated(r, "regression_isolated_brewing_stand_replay", 450, b -> {
				b.placeBrewingStand(2, 0, 2);
				b.configureBrewingStand(2, 0, 2, 0, 5,
						ss(0, ScenarioBuilder.waterBottle(1)),
						ss(1, ScenarioBuilder.waterBottle(1)),
						ss(2, ScenarioBuilder.waterBottle(1)),
						ss(3, Items.NETHER_WART, 1));
			});
		});
	}

	private static void differentialIsolated(DiffTestRunner r, String name, long ticks,
			java.util.function.Consumer<ScenarioBuilder> setup) {
		r.runDifferential(name, ticks, setup, Expect.active(ticks), true, null);
	}

	private static void buildActiveFurnaceHoppersChest(ScenarioBuilder b) {
		b.placeChest(2, 0, 1, Direction.NORTH);
		b.placeFurnace(2, 1, 2);
		b.placeHopper(2, 0, 2, Direction.NORTH);
		b.configureFurnace(2, 1, 2, 200, 190, 200,
				ss(0, Items.RAW_IRON, 2), ss(1, Items.COAL, 1));
		b.configureHopper(2, 0, 2, 0);
	}

	private static int countItem(ScenarioBuilder b, int x, int y, int z, Item item) {
		BlockEntity be = b.blockEntity(x, y, z);
		if (!(be instanceof Inventory inv)) {
			throw new AssertionError("Not an inventory at " + b.pos(x, y, z) + ": " + be);
		}
		int total = 0;
		for (int i = 0; i < inv.size(); i++) {
			ItemStack stack = inv.getStack(i);
			if (stack.isOf(item)) {
				total += stack.getCount();
			}
		}
		return total;
	}
}
