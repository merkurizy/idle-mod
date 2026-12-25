package dev.idlemod.offlineprogression.mixin;

import dev.idlemod.offlineprogression.OfflineProgression;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * TAIL of World#tickBlockEntities.
 *
 * Running the TAIL inject means the block entity tick loop actually ran for this world this tick
 * (ServerWorld skips the loop for idle empty dimensions). The ledger then advances the stamp of
 * every loaded chunk that is block-ticking, matching what vanilla actually ticked.
 */
@Mixin(World.class)
public abstract class WorldMixin {
	@Inject(method = "tickBlockEntities", at = @At("TAIL"))
	private void offlineprogression$afterTickBlockEntities(CallbackInfo ci) {
		if ((Object) this instanceof ServerWorld serverWorld) {
			try {
				OfflineProgression.LEDGER.onWorldTick(serverWorld);
			} catch (Throwable t) {
				OfflineProgression.LOGGER.error("Failed to advance live tick stamps in {}", serverWorld.getRegistryKey(), t);
			}
		}
	}
}
