package dev.idlemod.offlineprogression.difftest;

import dev.idlemod.offlineprogression.difftest.DiffTestRunner.Expect;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;

import java.util.ArrayList;
import java.util.List;

import static dev.idlemod.offlineprogression.difftest.ScenarioBuilder.ss;

/**
 * Differential scenarios: each builds identical setups in the reference and replay chunks, ticks
 * the reference arm with vanilla tickers and compares exact canonical state after replay.
 */
final class Scenarios {
	private Scenarios() {
	}

	static void runAll(DiffTestRunner r) {
		r.test("diff_hopper_furnace_full_setup", () -> {
			r.runDifferential("diff_hopper_furnace_full_setup", 500, b -> {
				b.placeChest(2, 0, 1, net.minecraft.util.math.Direction.NORTH);
				b.placeFurnace(2, 1, 2);
				b.placeHopper(2, 2, 2, net.minecraft.util.math.Direction.DOWN);
				b.placeHopper(1, 1, 2, net.minecraft.util.math.Direction.EAST);
				b.placeHopper(2, 0, 2, net.minecraft.util.math.Direction.NORTH);
				b.configureFurnace(2, 1, 2, 0, 0, 200);
				b.configureHopper(2, 2, 2, 0, ss(0, Items.RAW_IRON, 4));
				b.configureHopper(1, 1, 2, 2, ss(0, Items.COAL, 4));
				b.configureHopper(2, 0, 2, 5);
			}, Expect.active(500), true, () -> {
				checkBoth(r, b -> {
					DiffTestRunner.check(countItem(b, 2, 1, 2, Items.IRON_INGOT)
							+ countItem(b, 2, 0, 2, Items.IRON_INGOT)
							+ countItem(b, 2, 0, 1, Items.IRON_INGOT) >= 1,
							"furnace produced iron ingot into barrel/hopper");
				});
			});
		});

		r.test("diff_furnace_output_hopper_barrel", () -> {
			r.runDifferential("diff_furnace_output_hopper_barrel", 120, b -> {
				b.placeBarrel(2, 0, 1);
				b.placeFurnace(2, 1, 2);
				b.placeHopper(2, 0, 2, net.minecraft.util.math.Direction.NORTH);
				b.configureFurnace(2, 1, 2, 200, 190, 200,
						ss(0, Items.RAW_IRON, 3), ss(1, Items.COAL, 1));
				b.configureHopper(2, 0, 2, 0);
			}, Expect.active(120), true, () -> {
				checkBoth(r, b -> DiffTestRunner.check(countItem(b, 2, 0, 1, Items.IRON_INGOT) >= 1,
						"barrel received iron ingot"));
			});
		});

		r.test("diff_furnace_output_hopper_chest", () -> {
			r.runDifferential("diff_furnace_output_hopper_chest", 120, b -> {
				b.placeChest(2, 0, 1, net.minecraft.util.math.Direction.SOUTH);
				b.placeFurnace(2, 1, 2);
				b.placeHopper(2, 0, 2, net.minecraft.util.math.Direction.NORTH);
				b.configureFurnace(2, 1, 2, 200, 190, 200,
						ss(0, Items.RAW_IRON, 3), ss(1, Items.COAL, 1));
				b.configureHopper(2, 0, 2, 0);
			}, Expect.active(120), true, () -> {
				checkBoth(r, b -> DiffTestRunner.check(countItem(b, 2, 0, 1, Items.IRON_INGOT) >= 1,
						"chest received iron ingot"));
			});
		});

		r.test("diff_blocked_output_container_with_furnace", () -> {
			r.runDifferential("diff_blocked_output_container_with_furnace", 500, b -> {
				// The output barrel is completely full, so the hopper cannot push into it. The
				// furnace keeps smelting into the hopper until the hopper/furnace back up.
				b.placeBarrel(2, 0, 1);
				b.placeFurnace(2, 1, 2);
				b.placeHopper(2, 0, 2, net.minecraft.util.math.Direction.NORTH);
				configureFullContainer(b, 2, 0, 1, Items.STONE, 27);
				b.configureFurnace(2, 1, 2, 0, 0, 200,
						ss(0, Items.RAW_IRON, 8), ss(1, Items.COAL, 1));
				b.configureHopper(2, 0, 2, 0);
			}, Expect.active(500), true, () -> {
				checkBoth(r, b -> {
					DiffTestRunner.check(countItem(b, 2, 0, 1, Items.STONE) == 27 * 64,
							"full barrel remained full");
					DiffTestRunner.check(countItem(b, 2, 0, 1, Items.IRON_INGOT) == 0,
							"blocked barrel received no iron ingot");
					DiffTestRunner.check(countItem(b, 2, 0, 2, Items.IRON_INGOT)
							+ countItem(b, 2, 1, 2, Items.IRON_INGOT) >= 1,
							"furnace output remained in furnace/hopper");
				});
			});
		});

		r.test("diff_blocked_hopper_chain_full_downstream", () -> {
			r.runDifferential("diff_blocked_hopper_chain_full_downstream", 100, b -> {
				b.placeChest(2, 2, 2, net.minecraft.util.math.Direction.NORTH);
				b.placeHopper(2, 1, 2, net.minecraft.util.math.Direction.DOWN);
				b.placeHopper(2, 0, 2, net.minecraft.util.math.Direction.EAST);
				b.placeChest(3, 0, 2, net.minecraft.util.math.Direction.WEST);
				b.configureContainer(2, 2, 2, ss(0, Items.STONE, 32));
				b.configureHopper(2, 1, 2, 0);
				List<ScenarioBuilder.SlotStack> fullHopper = new ArrayList<>();
				for (int slot = 0; slot < 5; slot++) {
					fullHopper.add(ss(slot, Items.COBBLESTONE, 64));
				}
				b.configureHopper(2, 0, 2, 0, fullHopper.toArray(new ScenarioBuilder.SlotStack[0]));
			}, Expect.active(100), true, () -> {
				checkBoth(r, b -> {
					DiffTestRunner.check(countItem(b, 2, 0, 2, Items.STONE) == 0,
							"full downstream hopper kept its contents");
					DiffTestRunner.check(countItem(b, 3, 0, 2, Items.STONE) == 0,
							"downstream chest received nothing");
					DiffTestRunner.check(countItem(b, 2, 1, 2, Items.STONE) >= 1,
							"upstream hopper buffered stone while blocked");
				});
			});
		});

		r.test("diff_hopper_chain_cooldowns_forward_order", () -> {
			r.runDifferential("diff_hopper_chain_cooldowns_forward_order", 100, b -> {
				b.placeHopper(2, 0, 2, net.minecraft.util.math.Direction.EAST);
				b.placeHopper(3, 0, 2, net.minecraft.util.math.Direction.EAST);
				b.placeHopper(4, 0, 2, net.minecraft.util.math.Direction.EAST);
				b.placeChest(5, 0, 2, net.minecraft.util.math.Direction.WEST);
				b.configureHopper(2, 0, 2, 0, ss(0, Items.STONE, 5));
				b.configureHopper(3, 0, 2, 3);
				b.configureHopper(4, 0, 2, 8);
			}, Expect.active(100), true, () -> {
				checkBoth(r, b -> DiffTestRunner.check(countItem(b, 5, 0, 2, Items.STONE) >= 1,
						"chest received stone through chain"));
			});
		});

		r.test("diff_hopper_chain_cooldowns_reverse_order", () -> {
			r.runDifferential("diff_hopper_chain_cooldowns_reverse_order", 100, b -> {
				b.placeHopper(4, 0, 2, net.minecraft.util.math.Direction.EAST);
				b.placeHopper(3, 0, 2, net.minecraft.util.math.Direction.EAST);
				b.placeHopper(2, 0, 2, net.minecraft.util.math.Direction.EAST);
				b.placeChest(5, 0, 2, net.minecraft.util.math.Direction.WEST);
				b.configureHopper(2, 0, 2, 0, ss(0, Items.STONE, 5));
				b.configureHopper(3, 0, 2, 3);
				b.configureHopper(4, 0, 2, 8);
			}, Expect.active(100), true, () -> {
				checkBoth(r, b -> DiffTestRunner.check(countItem(b, 5, 0, 2, Items.STONE) >= 1,
						"chest received stone through reverse-ordered chain"));
			});
		});

		r.test("diff_hopper_chain_zero_cooldowns_forward", () -> {
			r.runDifferential("diff_hopper_chain_zero_cooldowns_forward", 60, b -> {
				b.placeHopper(2, 0, 2, net.minecraft.util.math.Direction.EAST);
				b.placeHopper(3, 0, 2, net.minecraft.util.math.Direction.EAST);
				b.placeHopper(4, 0, 2, net.minecraft.util.math.Direction.EAST);
				b.placeChest(5, 0, 2, net.minecraft.util.math.Direction.WEST);
				b.configureHopper(2, 0, 2, 0, ss(0, Items.STONE, 3));
				b.configureHopper(3, 0, 2, 0);
				b.configureHopper(4, 0, 2, 0);
			}, Expect.active(60), true, () -> {
				checkBoth(r, b -> DiffTestRunner.check(countItem(b, 5, 0, 2, Items.STONE) >= 1,
						"chest received stone with forward zero cooldown chain"));
			});
		});

		r.test("diff_hopper_chain_zero_cooldowns_reverse", () -> {
			r.runDifferential("diff_hopper_chain_zero_cooldowns_reverse", 60, b -> {
				b.placeHopper(4, 0, 2, net.minecraft.util.math.Direction.EAST);
				b.placeHopper(3, 0, 2, net.minecraft.util.math.Direction.EAST);
				b.placeHopper(2, 0, 2, net.minecraft.util.math.Direction.EAST);
				b.placeChest(5, 0, 2, net.minecraft.util.math.Direction.WEST);
				b.configureHopper(2, 0, 2, 0, ss(0, Items.STONE, 3));
				b.configureHopper(3, 0, 2, 0);
				b.configureHopper(4, 0, 2, 0);
			}, Expect.active(60), true, () -> {
				checkBoth(r, b -> DiffTestRunner.check(countItem(b, 5, 0, 2, Items.STONE) >= 1,
						"chest received stone with reverse zero cooldown chain"));
			});
		});

		r.test("diff_hopper_cooldown_delays_transfer", () -> {
			r.runDifferential("diff_hopper_cooldown_delays_transfer", 3, b -> {
				b.placeHopper(2, 0, 2, net.minecraft.util.math.Direction.EAST);
				b.placeChest(3, 0, 2, net.minecraft.util.math.Direction.WEST);
				b.configureHopper(2, 0, 2, 5, ss(0, Items.STONE, 1));
			}, Expect.active(3), true, () -> {
				checkBoth(r, b -> {
					DiffTestRunner.check(countItem(b, 2, 0, 2, Items.STONE) == 1, "hopper still holds stone");
					DiffTestRunner.check(countItem(b, 3, 0, 2, Items.STONE) == 0, "chest still empty");
					DiffTestRunner.checkEquals(2, ((dev.idlemod.offlineprogression.mixin.HopperBlockEntityAccessor)
							(Object) b.hopper(2, 0, 2)).offlineprogression$transferCooldown(),
							"hopper cooldown after 3 ticks");
				});
			});
		});

		r.test("diff_containers_hopper_variety", () -> {
			r.runDifferential("diff_containers_hopper_variety", 100, b -> {
				// chest above hopper -> hopper -> barrel below
				b.placeChest(1, 2, 1, net.minecraft.util.math.Direction.NORTH);
				b.placeHopper(1, 1, 1, net.minecraft.util.math.Direction.DOWN);
				b.placeBarrel(1, 0, 1);
				b.configureContainer(1, 2, 1, ss(0, Items.COBBLESTONE, 10));
				b.configureHopper(1, 1, 1, 0);

				// barrel above hopper -> hopper -> trapped chest
				b.placeBarrel(5, 2, 1);
				b.placeHopper(5, 1, 1, net.minecraft.util.math.Direction.NORTH);
				b.placeTrappedChest(5, 1, 0, net.minecraft.util.math.Direction.NORTH);
				b.configureContainer(5, 2, 1, ss(0, Items.DIRT, 5));
				b.configureHopper(5, 1, 1, 0);

				// double chest: top hopper pushes in, bottom hopper pulls out to barrel
				b.placeDoubleChestX(9, 1, 1);
				b.placeHopper(9, 2, 1, net.minecraft.util.math.Direction.DOWN);
				b.placeHopper(9, 0, 1, net.minecraft.util.math.Direction.NORTH);
				b.placeBarrel(9, 0, 0);
				b.configureHopper(9, 2, 1, 0, ss(0, Items.SAND, 8));
				b.configureHopper(9, 0, 1, 0);

				// trapped chest above hopper -> hopper -> chest
				b.placeTrappedChest(12, 2, 1, net.minecraft.util.math.Direction.NORTH);
				b.placeHopper(12, 1, 1, net.minecraft.util.math.Direction.EAST);
				b.placeChest(13, 1, 1, net.minecraft.util.math.Direction.NORTH);
				b.configureContainer(12, 2, 1, ss(0, Items.GRAVEL, 5));
				b.configureHopper(12, 1, 1, 0);
			}, Expect.active(100), true, () -> {
				checkBoth(r, b -> {
					DiffTestRunner.check(countItem(b, 1, 0, 1, Items.COBBLESTONE) >= 1, "barrel got cobblestone");
					DiffTestRunner.check(countItem(b, 5, 1, 0, Items.DIRT) >= 1, "trapped chest got dirt");
					DiffTestRunner.check(countItem(b, 9, 0, 0, Items.SAND) >= 1, "barrel got sand from double chest");
					DiffTestRunner.check(countItem(b, 13, 1, 1, Items.GRAVEL) >= 1, "chest got gravel from trapped chest");
				});
			});
		});

		r.test("diff_smoker_with_hoppers_and_barrel", () -> {
			r.runDifferential("diff_smoker_with_hoppers_and_barrel", 260, b -> {
				b.placeBarrel(2, 0, 1);
				b.placeSmoker(2, 1, 2);
				b.placeHopper(2, 2, 2, net.minecraft.util.math.Direction.DOWN);
				b.placeHopper(1, 1, 2, net.minecraft.util.math.Direction.EAST);
				b.placeHopper(2, 0, 2, net.minecraft.util.math.Direction.NORTH);
				b.configureFurnace(2, 1, 2, 0, 0, 100);
				b.configureHopper(2, 2, 2, 0, ss(0, Items.COD, 3));
				b.configureHopper(1, 1, 2, 1, ss(0, Items.COAL, 2));
				b.configureHopper(2, 0, 2, 0);
			}, Expect.active(260), true, () -> {
				checkBoth(r, b -> DiffTestRunner.check(countItem(b, 2, 0, 1, Items.COOKED_COD) >= 1,
						"barrel received cooked cod"));
			});
		});

		r.test("diff_blast_furnace_with_hopper_and_chest", () -> {
			r.runDifferential("diff_blast_furnace_with_hopper_and_chest", 160, b -> {
				b.placeChest(6, 0, 1, net.minecraft.util.math.Direction.NORTH);
				b.placeBlastFurnace(6, 1, 2);
				b.placeHopper(6, 0, 2, net.minecraft.util.math.Direction.NORTH);
				b.configureFurnace(6, 1, 2, 200, 80, 100,
						ss(0, Items.RAW_IRON, 2), ss(1, Items.COAL, 1));
				b.configureHopper(6, 0, 2, 0);
			}, Expect.active(160), true, () -> {
				checkBoth(r, b -> DiffTestRunner.check(countItem(b, 6, 0, 1, Items.IRON_INGOT) >= 1,
						"chest received iron ingot from blast furnace"));
			});
		});

		r.test("diff_brewing_stand_with_hoppers_and_chest", () -> {
			r.runDifferential("diff_brewing_stand_with_hoppers_and_chest", 500, b -> {
				b.placeBrewingStand(10, 0, 2);
				b.placeHopper(10, 1, 2, net.minecraft.util.math.Direction.DOWN);
				b.placeHopper(10, -1, 2, net.minecraft.util.math.Direction.NORTH);
				b.placeChest(10, -1, 1, net.minecraft.util.math.Direction.NORTH);
				b.configureBrewingStand(10, 0, 2, 0, 5,
						ss(0, ScenarioBuilder.waterBottle(1)),
						ss(1, ScenarioBuilder.waterBottle(1)),
						ss(2, ScenarioBuilder.waterBottle(1)));
				b.configureHopper(10, 1, 2, 0, ss(0, Items.NETHER_WART, 2));
				// Keep the output hopper on cooldown until the 400-tick brew has finished,
				// otherwise it drains the water bottles early and vanilla aborts the brew.
				b.configureHopper(10, -1, 2, 450);
			}, Expect.active(500), true, () -> {
				checkBoth(r, b -> {
					DiffTestRunner.check(countItem(b, 10, -1, 1, Items.POTION) >= 1,
							"chest received brewed potion");
					DiffTestRunner.check(countAwkwardPotion(b, 10, -1, 1) >= 1,
							"chest received awkward potion");
				});
			});
		});

		r.test("diff_multiple_machines_one_component", () -> {
			r.runDifferential("diff_multiple_machines_one_component", 500, b -> {
				b.placeFurnace(2, 1, 2);
				b.placeFurnace(4, 1, 2);
				b.placeHopper(2, 2, 2, net.minecraft.util.math.Direction.DOWN);
				b.placeHopper(4, 2, 2, net.minecraft.util.math.Direction.DOWN);
				b.placeHopper(1, 1, 2, net.minecraft.util.math.Direction.EAST);
				b.placeHopper(5, 1, 2, net.minecraft.util.math.Direction.WEST);
				b.placeHopper(2, 0, 2, net.minecraft.util.math.Direction.EAST);
				b.placeHopper(4, 0, 2, net.minecraft.util.math.Direction.WEST);
				b.placeHopper(3, 0, 2, net.minecraft.util.math.Direction.NORTH);
				b.placeChest(3, 0, 1, net.minecraft.util.math.Direction.NORTH);
				b.configureFurnace(2, 1, 2, 0, 0, 200);
				b.configureFurnace(4, 1, 2, 0, 0, 200);
				b.configureHopper(2, 2, 2, 0, ss(0, Items.RAW_IRON, 3));
				b.configureHopper(4, 2, 2, 0, ss(0, Items.RAW_IRON, 3));
				b.configureHopper(1, 1, 2, 2, ss(0, Items.COAL, 2));
				b.configureHopper(5, 1, 2, 1, ss(0, Items.COAL, 2));
				b.configureHopper(2, 0, 2, 0);
				b.configureHopper(4, 0, 2, 0);
				b.configureHopper(3, 0, 2, 0);
			}, Expect.active(500), true, () -> {
				checkBoth(r, b -> DiffTestRunner.check(countItem(b, 3, 0, 1, Items.IRON_INGOT) >= 1,
						"merged chest received iron ingot"));
			});
		});

		r.test("diff_mixed_active_and_quiescent_components", () -> {
			r.runDifferential("diff_mixed_active_and_quiescent_components", 200, b -> {
				// active furnace component
				b.placeBarrel(2, 0, 1);
				b.placeFurnace(2, 1, 2);
				b.placeHopper(2, 0, 2, net.minecraft.util.math.Direction.NORTH);
				b.configureFurnace(2, 1, 2, 200, 190, 200,
						ss(0, Items.RAW_IRON, 2), ss(1, Items.COAL, 1));
				b.configureHopper(2, 0, 2, 0);
				// quiescent empty hopper component
				b.placeHopper(6, 0, 2, net.minecraft.util.math.Direction.EAST);
				b.placeChest(7, 0, 2, net.minecraft.util.math.Direction.WEST);
				b.configureHopper(6, 0, 2, 0);
				// quiescent blocked hopper into full chest
				b.placeHopper(10, 0, 2, net.minecraft.util.math.Direction.EAST);
				b.placeChest(11, 0, 2, net.minecraft.util.math.Direction.WEST);
				b.configureHopper(10, 0, 2, 0, ss(0, Items.DIRT, 1));
				configureFullChest(b, 11, 0, 2, Items.STONE);
			}, Expect.active(200), true, () -> {
				checkBoth(r, b -> {
					DiffTestRunner.check(countItem(b, 2, 0, 1, Items.IRON_INGOT) >= 1, "barrel received ingot");
					DiffTestRunner.check(countItem(b, 10, 0, 2, Items.DIRT) == 1, "blocked hopper still holds dirt");
				});
			});
		});

		r.test("diff_quiescent_all_components", () -> {
			r.runDifferential("diff_quiescent_all_components", 300, b -> {
				// empty hopper into empty chest
				b.placeHopper(2, 0, 2, net.minecraft.util.math.Direction.EAST);
				b.placeChest(3, 0, 2, net.minecraft.util.math.Direction.WEST);
				b.configureHopper(2, 0, 2, 0);
				// blocked hopper into full chest
				b.placeHopper(6, 0, 2, net.minecraft.util.math.Direction.EAST);
				b.placeChest(7, 0, 2, net.minecraft.util.math.Direction.WEST);
				b.configureHopper(6, 0, 2, 0, ss(0, Items.DIRT, 1));
				configureFullChest(b, 7, 0, 2, Items.STONE);
				// furnace with blocked output
				b.placeFurnace(10, 0, 2);
				b.configureFurnace(10, 0, 2, 0, 0, 200,
						ss(0, Items.RAW_IRON, 1), ss(1, Items.COAL, 1), ss(2, Items.COBBLESTONE, 64));
			}, Expect.quiescent(300), false, () -> checkBoth(r, b -> {
				DiffTestRunner.check(countItem(b, 6, 0, 2, Items.DIRT) == 1, "blocked hopper still holds dirt");
				DiffTestRunner.check(countItem(b, 10, 0, 2, Items.RAW_IRON) == 1, "blocked furnace keeps input");
			}));
		});

		r.test("diff_brewing_fresh_transient_refresh_then_quiescence", () -> {
			r.runDifferential("diff_brewing_fresh_transient_refresh_then_quiescence", 300, b -> {
				// A freshly constructed 1.20.1 brewing stand has slotsEmptyLastTick == null, so its
				// first tick initializes the transient array and rewrites the same bottle state;
				// the first replay batch therefore pays ticks before the stand becomes quiescent.
				b.placeBrewingStand(13, 0, 2);
				b.configureBrewingStand(13, 0, 2, 0, 0);
			}, new Expect(128, 172, 0, 0, 0, 0), false);
		});

		r.test("diff_furnace_mid_batch_quiescence", () -> {
			r.runDifferential("diff_furnace_mid_batch_quiescence", 400, b -> {
				b.placeFurnace(2, 0, 2);
				b.configureFurnace(2, 0, 2, 0, 0, 200,
						ss(0, Items.RAW_IRON, 1), ss(1, Items.WOODEN_SHOVEL, 1));
			}, new Expect(256, 144, 0, 0, 0, 0), true, () -> {
				checkBoth(r, b -> DiffTestRunner.check(countItem(b, 2, 0, 2, Items.IRON_INGOT) == 1,
						"furnace produced exactly one ingot"));
			});
		});

		r.test("diff_brewing_auto_refuel_then_quiescence", () -> {
			r.runDifferential("diff_brewing_auto_refuel_then_quiescence", 300, b -> {
				b.placeBrewingStand(2, 0, 2);
				b.configureBrewingStand(2, 0, 2, 0, 0, ss(4, Items.BLAZE_POWDER, 1));
			}, new Expect(128, 172, 0, 0, 0, 0), true, () -> {
				checkBoth(r, b -> DiffTestRunner.check(countItem(b, 2, 0, 2, Items.BLAZE_POWDER) == 0,
						"blaze powder consumed by auto-refuel"));
			});
		});
	}

	// ------------------------------------------------------------------ helpers

	private static void configureFullChest(ScenarioBuilder b, int x, int y, int z, Item item) {
		configureFullContainer(b, x, y, z, item, 27);
	}

	private static void configureFullContainer(ScenarioBuilder b, int x, int y, int z, Item item, int slots) {
		List<ScenarioBuilder.SlotStack> stacks = new ArrayList<>();
		for (int slot = 0; slot < slots; slot++) {
			stacks.add(ss(slot, item, 64));
		}
		b.configureContainer(x, y, z, stacks.toArray(new ScenarioBuilder.SlotStack[0]));
	}

	private static int countAwkwardPotion(ScenarioBuilder b, int x, int y, int z) {
		BlockEntity be = b.blockEntity(x, y, z);
		if (!(be instanceof Inventory inv)) {
			throw new AssertionError("Not an inventory at " + b.pos(x, y, z) + ": " + be);
		}
		int total = 0;
		for (int i = 0; i < inv.size(); i++) {
			ItemStack stack = inv.getStack(i);
			if (stack.isOf(Items.POTION)
					&& net.minecraft.potion.PotionUtil.getPotion(stack) == net.minecraft.potion.Potions.AWKWARD) {
				total += stack.getCount();
			}
		}
		return total;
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
