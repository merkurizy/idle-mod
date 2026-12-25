package dev.idlemod.offlineprogression.difftest;

import dev.idlemod.offlineprogression.ChunkLedger;
import dev.idlemod.offlineprogression.OfflineProgression;
import dev.idlemod.offlineprogression.difftest.DiffTestRunner.Delta;
import dev.idlemod.offlineprogression.difftest.DiffTestRunner.Expect;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.entity.vehicle.ChestMinecartEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.Direction;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static dev.idlemod.offlineprogression.difftest.ScenarioBuilder.ss;

/** Stage 2 cross-chunk differential and fail-closed scenarios. */
final class Stage2Scenarios {
	private Stage2Scenarios() {
	}

	static void runAll(DiffTestRunner r) {
		r.test("diff_cross_chunk_2chunk_hopper_transfer", () -> {
			r.runDifferential("diff_cross_chunk_2chunk_hopper_transfer", 100, b -> {
				b.placeChest(13, 1, 2, Direction.NORTH);
				b.placeHopper(13, 0, 2, Direction.EAST);
				b.placeChest(14, 0, 2, Direction.WEST);
				b.configureContainer(13, 1, 2, ss(0, Items.STONE, 64));
				b.configureHopper(13, 0, 2, 0);
			}, Expect.active(100), true, () -> {
				checkBoth(r, b -> {
					int total = countItem(b, 13, 1, 2, Items.STONE)
							+ countItem(b, 13, 0, 2, Items.STONE)
							+ countItem(b, 14, 0, 2, Items.STONE);
					DiffTestRunner.checkEquals(64, total, "two-chunk hopper conserved stone");
					DiffTestRunner.check(countItem(b, 14, 0, 2, Items.STONE) >= 1,
							"destination chest in next chunk received stone");
				});
			});
		});

		r.test("diff_cross_chunk_3chunk_hopper_chain", () -> {
			r.runDifferential("diff_cross_chunk_3chunk_hopper_chain", 300, b -> {
				for (int x = 13; x <= 30; x++) {
					b.placeHopper(x, 0, 2, Direction.EAST);
				}
				b.placeChest(31, 0, 2, Direction.WEST);
				b.configureHopper(13, 0, 2, 0, ss(0, Items.STONE, 64));
				for (int x = 14; x <= 30; x++) {
					b.configureHopper(x, 0, 2, 0);
				}
			}, Expect.active(300), true, () -> {
				checkBoth(r, b -> {
					int total = 0;
					for (int x = 13; x <= 30; x++) {
						total += countItem(b, x, 0, 2, Items.STONE);
					}
					total += countItem(b, 31, 0, 2, Items.STONE);
					DiffTestRunner.checkEquals(64, total, "three-chunk hopper chain conserved stone");
					DiffTestRunner.check(countItem(b, 31, 0, 2, Items.STONE) >= 1,
							"three-chunk chain delivered stone to chunk 2 chest");
				});
			});
		});

		r.test("diff_cross_chunk_furnace_input_fuel_output", () -> {
			r.runDifferential("diff_cross_chunk_furnace_input_fuel_output", 400, b -> {
				b.placeFurnace(14, 1, 2);
				b.configureFurnace(14, 1, 2, 0, 0, 200);
				b.placeChest(14, 3, 2, Direction.NORTH);
				b.configureContainer(14, 3, 2, ss(0, Items.RAW_IRON, 16));
				b.placeHopper(14, 2, 2, Direction.DOWN);
				b.configureHopper(14, 2, 2, 0);
				b.placeHopper(13, 1, 2, Direction.EAST);
				b.configureHopper(13, 1, 2, 0, ss(0, Items.COAL, 4));
				b.placeHopper(14, 0, 2, Direction.WEST);
				b.configureHopper(14, 0, 2, 0);
				b.placeChest(13, 0, 2, Direction.NORTH);
			}, Expect.active(400), true, () -> {
				checkBoth(r, b -> {
					DiffTestRunner.check(countItem(b, 13, 0, 2, Items.IRON_INGOT) >= 1,
							"cross-chunk furnace output reached chunk 0 chest");
					int raw = countItem(b, 14, 3, 2, Items.RAW_IRON)
							+ countItem(b, 14, 2, 2, Items.RAW_IRON)
							+ countItem(b, 14, 1, 2, Items.RAW_IRON);
					int ingots = countItem(b, 14, 0, 2, Items.IRON_INGOT)
							+ countItem(b, 14, 1, 2, Items.IRON_INGOT)
							+ countItem(b, 13, 0, 2, Items.IRON_INGOT);
					DiffTestRunner.checkEquals(16, raw + ingots, "cross-chunk furnace conserved iron");
				});
			});
		});

		r.test("diff_cross_chunk_double_chest", () -> {
			r.runDifferential("diff_cross_chunk_double_chest", 100, b -> {
				b.placeChest(12, 1, 2, Direction.NORTH);
				b.placeHopper(12, 0, 2, Direction.EAST);
				b.placeDoubleChestX(13, 0, 2);
				b.configureContainer(12, 1, 2, ss(0, Items.STONE, 32));
				b.configureHopper(12, 0, 2, 0);
			}, Expect.active(100), true, () -> {
				checkBoth(r, b -> {
					int total = countItem(b, 12, 1, 2, Items.STONE)
							+ countItem(b, 12, 0, 2, Items.STONE)
							+ countItem(b, 13, 0, 2, Items.STONE)
							+ countItem(b, 14, 0, 2, Items.STONE);
					DiffTestRunner.checkEquals(32, total, "cross-chunk double chest conserved stone");
					int chest = countItem(b, 13, 0, 2, Items.STONE) + countItem(b, 14, 0, 2, Items.STONE);
					DiffTestRunner.check(chest >= 1, "cross-chunk double chest received stone");
				});
			});
		});

		r.test("diff_cross_chunk_trapped_chest", () -> {
			r.runDifferential("diff_cross_chunk_trapped_chest", 100, b -> {
				b.placeChest(13, 1, 2, Direction.NORTH);
				b.placeHopper(13, 0, 2, Direction.EAST);
				b.placeTrappedChest(14, 0, 2, Direction.WEST);
				b.configureContainer(13, 1, 2, ss(0, Items.DIRT, 16));
				b.configureHopper(13, 0, 2, 0);
			}, Expect.active(100), true, () -> {
				checkBoth(r, b -> {
					int total = countItem(b, 13, 1, 2, Items.DIRT)
							+ countItem(b, 13, 0, 2, Items.DIRT)
							+ countItem(b, 14, 0, 2, Items.DIRT);
					DiffTestRunner.checkEquals(16, total, "cross-chunk trapped chest conserved dirt");
					DiffTestRunner.check(countItem(b, 14, 0, 2, Items.DIRT) >= 1,
							"cross-chunk trapped chest received dirt");
				});
			});
		});

		r.test("diff_cross_chunk_barrel", () -> {
			r.runDifferential("diff_cross_chunk_barrel", 100, b -> {
				b.placeChest(13, 1, 2, Direction.NORTH);
				b.placeHopper(13, 0, 2, Direction.EAST);
				b.placeBarrel(14, 0, 2);
				b.configureContainer(13, 1, 2, ss(0, Items.GRAVEL, 16));
				b.configureHopper(13, 0, 2, 0);
			}, Expect.active(100), true, () -> {
				checkBoth(r, b -> {
					int total = countItem(b, 13, 1, 2, Items.GRAVEL)
							+ countItem(b, 13, 0, 2, Items.GRAVEL)
							+ countItem(b, 14, 0, 2, Items.GRAVEL);
					DiffTestRunner.checkEquals(16, total, "cross-chunk barrel conserved gravel");
					DiffTestRunner.check(countItem(b, 14, 0, 2, Items.GRAVEL) >= 1,
							"cross-chunk barrel received gravel");
				});
			});
		});

		r.test("diff_cross_chunk_blocked_full_chest_quiescent", () -> {
			r.runDifferential("diff_cross_chunk_blocked_full_chest_quiescent", 100, b -> {
				b.placeHopper(13, 0, 2, Direction.EAST);
				b.placeChest(14, 0, 2, Direction.WEST);
				b.configureHopper(13, 0, 2, 0, ss(0, Items.DIRT, 1));
				configureFullContainer(b, 14, 0, 2, Items.STONE, 27);
			}, Expect.quiescent(100), false, () -> {
				checkBoth(r, b -> {
					DiffTestRunner.checkEquals(27 * 64, countItem(b, 14, 0, 2, Items.STONE),
							"full destination chest stayed full");
					DiffTestRunner.checkEquals(1, countItem(b, 13, 0, 2, Items.DIRT),
							"blocked cross-chunk hopper kept dirt");
				});
			});
		});

		r.test("diff_cross_chunk_cooldown_orders", () -> {
			r.runDifferential("diff_cross_chunk_cooldown_orders", 100, b -> {
				// row 1: forward placement order
				b.placeHopper(13, 0, 4, Direction.EAST);
				b.placeHopper(14, 0, 4, Direction.EAST);
				b.placeHopper(15, 0, 4, Direction.EAST);
				b.placeChest(16, 0, 4, Direction.WEST);
				b.configureHopper(13, 0, 4, 0, ss(0, Items.STONE, 5));
				b.configureHopper(14, 0, 4, 3);
				b.configureHopper(15, 0, 4, 8);
				// row 2: reverse placement order with different cooldowns
				b.placeChest(16, 0, 8, Direction.WEST);
				b.placeHopper(15, 0, 8, Direction.EAST);
				b.placeHopper(14, 0, 8, Direction.EAST);
				b.placeHopper(13, 0, 8, Direction.EAST);
				b.configureHopper(13, 0, 8, 0, ss(0, Items.GRAVEL, 5));
				b.configureHopper(14, 0, 8, 5);
				b.configureHopper(15, 0, 8, 0);
			}, Expect.active(100), true, () -> {
				checkBoth(r, b -> {
					DiffTestRunner.check(countItem(b, 16, 0, 4, Items.STONE) >= 1,
							"forward cross-chunk cooldown chain delivered stone");
					DiffTestRunner.check(countItem(b, 16, 0, 8, Items.GRAVEL) >= 1,
							"reverse cross-chunk cooldown chain delivered gravel");
				});
			});
		});

		r.test("diff_cross_chunk_multiple_furnace_lines", () -> {
			r.runDifferential("diff_cross_chunk_multiple_furnace_lines", 300, b -> {
				for (int z : new int[]{2, 8}) {
					b.placeFurnace(14, 1, z);
					b.configureFurnace(14, 1, z, 0, 0, 200);
					b.placeChest(14, 3, z, Direction.NORTH);
					b.configureContainer(14, 3, z, ss(0, Items.RAW_IRON, 8));
					b.placeHopper(14, 2, z, Direction.DOWN);
					b.configureHopper(14, 2, z, 0);
					b.placeHopper(13, 1, z, Direction.EAST);
					b.configureHopper(13, 1, z, 0, ss(0, Items.COAL, 3));
					b.placeHopper(14, 0, z, Direction.WEST);
					b.configureHopper(14, 0, z, 0);
					b.placeChest(13, 0, z, Direction.NORTH);
				}
			}, Expect.active(300), true, () -> {
				checkBoth(r, b -> {
					DiffTestRunner.check(countItem(b, 13, 0, 2, Items.IRON_INGOT) >= 1,
							"first cross-chunk furnace line delivered ingot");
					DiffTestRunner.check(countItem(b, 13, 0, 8, Items.IRON_INGOT) >= 1,
							"second cross-chunk furnace line delivered ingot");
				});
			});
		});

		// ------------------------------------------------------------------ fail closed

		r.test("edge_cross_chunk_unsupported_shulker_rejects", () -> {
			r.cleanupPair();
			ScenarioBuilder b = r.newReplayBuilder();
			b.placeHopper(13, 0, 2, Direction.EAST);
			b.configureHopper(13, 0, 2, 0, ss(0, Items.STONE, 1));
			b.place(14, 0, 2, Blocks.WHITE_SHULKER_BOX.getDefaultState());
			r.freshReplayEpoch(null);
			Map<String, String> before = r.snapshotReplay();
			Delta d = r.replayTicks(100);
			DiffTestRunner.assertExpect("cross-chunk shulker rejected", Expect.rejected(100), d);
			DiffTestRunner.assertSnapshotsEqual("cross-chunk shulker unchanged", before, r.snapshotReplay());
			DiffTestRunner.checkEquals(1, countItem(b, 13, 0, 2, Items.STONE), "hopper kept stone");
			r.cleanupPair();
		});

		r.test("edge_cross_chunk_entity_inventory_rejects", () -> {
			r.cleanupPair();
			ScenarioBuilder b = r.newReplayBuilder();
			b.placeHopper(13, 0, 2, Direction.EAST);
			b.configureHopper(13, 0, 2, 0, ss(0, Items.DIRT, 1));
			BlockPos target = b.pos(14, 0, 2);
			ChestMinecartEntity cart = new ChestMinecartEntity(r.world(),
					target.getX() + 0.5, target.getY() + 0.5, target.getZ() + 0.5);
			cart.setStack(0, new ItemStack(Items.STONE, 1));
			r.world().spawnEntity(cart);
			r.freshReplayEpoch(null);
			Map<String, String> before = r.snapshotReplay();
			Delta d = r.replayTicks(100);
			DiffTestRunner.assertExpect("cross-chunk entity inventory rejected", Expect.rejected(100), d);
			DiffTestRunner.assertSnapshotsEqual("cross-chunk entity inventory unchanged", before, r.snapshotReplay());
			DiffTestRunner.checkEquals(1, countItem(b, 13, 0, 2, Items.DIRT), "hopper kept dirt");
			DiffTestRunner.check(cart.getStack(0).isOf(Items.STONE) && cart.getStack(0).getCount() == 1,
					"minecart inventory untouched");
			r.cleanupPair();
		});

		r.test("edge_cross_chunk_new_container_after_epoch_rejects", () -> {
			r.cleanupPair();
			ScenarioBuilder b = r.newReplayBuilder();
			b.placeHopper(13, 0, 2, Direction.EAST);
			b.configureHopper(13, 0, 2, 0, ss(0, Items.DIRT, 1));
			r.freshReplayEpoch(e -> {
				// Consumer runs after every arm chunk's epoch was captured.
				r.newReplayBuilder().placeChest(14, 0, 2, Direction.WEST);
			});
			Map<String, String> before = r.snapshotReplay();
			Delta d = r.replayTicks(100);
			DiffTestRunner.assertExpect("new cross-chunk container rejected", Expect.rejected(100), d);
			DiffTestRunner.assertSnapshotsEqual("new cross-chunk container unchanged", before, r.snapshotReplay());
			DiffTestRunner.checkEquals(1, countItem(b, 13, 0, 2, Items.DIRT), "hopper kept dirt");
			DiffTestRunner.checkEquals(0, countItem(b, 14, 0, 2, Items.DIRT), "new chest stayed empty");
			r.cleanupPair();
		});

		r.test("edge_cross_chunk_incomplete_epoch_rejects", () -> {
			r.cleanupPair();
			ScenarioBuilder b = r.newReplayBuilder();
			b.placeHopper(13, 0, 2, Direction.EAST);
			b.placeChest(14, 0, 2, Direction.WEST);
			b.configureHopper(13, 0, 2, 0, ss(0, Items.STONE, 1));
			ChunkPos second = new ChunkPos(r.repPos().x + 1, r.repPos().z);
			r.freshReplayEpoch(e -> {
				if (e.chunkPos.equals(second)) {
					e.setEpochComplete(false);
				}
			});
			Map<String, String> before = r.snapshotReplay();
			Delta d = r.replayTicks(100);
			DiffTestRunner.assertExpect("cross-chunk incomplete epoch rejected", Expect.rejected(100), d);
			DiffTestRunner.assertSnapshotsEqual("cross-chunk incomplete epoch unchanged", before, r.snapshotReplay());
			DiffTestRunner.checkEquals(1, countItem(b, 13, 0, 2, Items.STONE), "hopper kept stone");
			r.cleanupPair();
		});

		r.test("edge_cross_chunk_new_external_hopper_after_epoch_rejects", () -> {
			r.cleanupPair();
			ScenarioBuilder b = r.newReplayBuilder();
			// Epoch component wholly in chunk 0: hopper pushing into a chest on the boundary.
			b.placeHopper(12, 0, 2, Direction.EAST);
			b.placeChest(13, 0, 2, Direction.EAST);
			b.configureHopper(12, 0, 2, 0, ss(0, Items.DIRT, 1));
			r.freshReplayEpoch(e -> {
				// A new cross-chunk hopper in chunk 1 pulls from the epoch chest after the epoch.
				ScenarioBuilder after = r.newReplayBuilder();
				after.placeHopper(14, 0, 2, Direction.WEST);
				after.configureHopper(14, 0, 2, 0, ss(0, Items.STONE, 1));
			});
			Map<String, String> before = r.snapshotReplay();
			Delta d = r.replayTicks(100);
			DiffTestRunner.assertExpect("new external cross-chunk hopper rejected", Expect.rejected(100), d);
			DiffTestRunner.assertSnapshotsEqual("new external cross-chunk hopper unchanged", before,
					r.snapshotReplay());
			DiffTestRunner.checkEquals(1, countItem(b, 12, 0, 2, Items.DIRT), "epoch hopper kept dirt");
			DiffTestRunner.checkEquals(1, countItem(b, 14, 0, 2, Items.STONE), "new hopper kept stone");
			r.cleanupPair();
		});

		r.test("edge_cross_chunk_scheduled_tick_rejects", () -> {
			r.cleanupPair();
			ScenarioBuilder b = r.newReplayBuilder();
			b.placeHopper(13, 0, 2, Direction.EAST);
			b.placeChest(14, 0, 2, Direction.WEST);
			b.configureHopper(13, 0, 2, 0, ss(0, Items.STONE, 1));
			BlockPos scheduled = new BlockPos(r.repPos().getStartX() + 16 + 5, 100, r.repPos().getStartZ() + 5);
			r.world().scheduleBlockTick(scheduled, Blocks.REDSTONE_LAMP, 100);
			r.freshReplayEpoch(null);
			Map<String, String> before = r.snapshotReplay();
			Delta d = r.replayTicks(100);
			DiffTestRunner.assertExpect("cross-chunk scheduled tick rejected", Expect.rejected(100), d);
			DiffTestRunner.assertSnapshotsEqual("cross-chunk scheduled tick unchanged", before, r.snapshotReplay());
			DiffTestRunner.checkEquals(1, countItem(b, 13, 0, 2, Items.STONE), "hopper kept stone");
			r.cleanupPair();
		});
	}

	private static void configureFullContainer(ScenarioBuilder b, int x, int y, int z, Item item, int slots) {
		List<ScenarioBuilder.SlotStack> stacks = new ArrayList<>();
		for (int slot = 0; slot < slots; slot++) {
			stacks.add(ss(slot, item, 64));
		}
		b.configureContainer(x, y, z, stacks.toArray(new ScenarioBuilder.SlotStack[0]));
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

	private interface BuilderCheck {
		void run(ScenarioBuilder b);
	}

	private static void checkBoth(DiffTestRunner r, BuilderCheck check) {
		check.run(r.newRefBuilder());
		check.run(r.newReplayBuilder());
	}
}
