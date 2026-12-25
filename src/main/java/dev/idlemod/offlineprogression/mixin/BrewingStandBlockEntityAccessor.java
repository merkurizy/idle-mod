package dev.idlemod.offlineprogression.mixin;

import net.minecraft.block.entity.BrewingStandBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Read-only access to BrewingStandBlockEntity state needed for quiescence detection.
 * Yarn 1.20.1: package-private int fields brewTime and fuel.
 */
@Mixin(BrewingStandBlockEntity.class)
public interface BrewingStandBlockEntityAccessor {
	@Accessor("brewTime")
	int offlineprogression$brewTime();

	@Accessor("fuel")
	int offlineprogression$fuel();

	@Accessor("slotsEmptyLastTick")
	boolean[] offlineprogression$slotsEmptyLastTick();

	@Accessor("slotsEmptyLastTick")
	void offlineprogression$setSlotsEmptyLastTick(boolean[] value);
}
