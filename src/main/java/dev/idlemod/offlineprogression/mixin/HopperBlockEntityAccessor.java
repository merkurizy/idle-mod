package dev.idlemod.offlineprogression.mixin;

import net.minecraft.block.entity.HopperBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Hopper tick state used by replay: transferCooldown is persisted in NBT (TransferCooldown);
 * lastTickTime is transient and only compares hopper tick ordering within a tick.
 */
@Mixin(HopperBlockEntity.class)
public interface HopperBlockEntityAccessor {
	@Accessor("transferCooldown")
	int offlineprogression$transferCooldown();

	@Accessor("transferCooldown")
	void offlineprogression$setTransferCooldown(int cooldown);

	@Accessor("lastTickTime")
	long offlineprogression$lastTickTime();

	@Accessor("lastTickTime")
	void offlineprogression$setLastTickTime(long time);
}
