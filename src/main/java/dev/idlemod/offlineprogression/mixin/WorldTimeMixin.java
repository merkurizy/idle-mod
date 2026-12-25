package dev.idlemod.offlineprogression.mixin;

import net.minecraft.server.world.ServerWorld;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Virtual time for hopper cooldown ordering during replay.
 *
 * <p>{@code HopperBlockEntity.serverTick} writes {@code World#getTime()} into lastTickTime and
 * transfer compares hoppers' lastTickTime. During a replay tick, getTime must return the virtual
 * tick (see {@link dev.idlemod.offlineprogression.ReplayContext}) instead of live game time.
 */
@Mixin(World.class)
public abstract class WorldTimeMixin {
	@Inject(method = "getTime", at = @At("HEAD"), cancellable = true)
	private void offlineprogression$virtualTime(CallbackInfoReturnable<Long> cir) {
		if ((Object) this instanceof ServerWorld serverWorld) {
			long virtual = dev.idlemod.offlineprogression.ReplayContext.virtualTime(serverWorld);
			if (virtual >= 0L) {
				cir.setReturnValue(virtual);
			}
		}
	}
}
