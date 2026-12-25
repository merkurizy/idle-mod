package dev.idlemod.offlineprogression.mixin;

import dev.idlemod.offlineprogression.ChunkLedger;
import dev.idlemod.offlineprogression.Journal;
import dev.idlemod.offlineprogression.OfflineProgression;
import net.minecraft.nbt.NbtCompound;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.ProtoChunk;
import net.minecraft.world.chunk.WorldChunk;
import net.minecraft.world.poi.PointOfInterestStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Persists the ledger stamp inside the chunk NBT root compound by injecting into ChunkSerializer
 * directly at its static write/read methods.
 *
 * <p>Yarn 1.20.1 targets (ChunkSerializer static methods in net.minecraft.world):
 *   serialize(ServerWorld, Chunk) -> NbtCompound
 *   deserialize(ServerWorld, PointOfInterestStorage, ChunkPos, NbtCompound) -> ProtoChunk
 */
@Mixin(net.minecraft.world.ChunkSerializer.class)
public abstract class ChunkSerializerMixin {
	@Inject(method = "serialize", at = @At("RETURN"))
	private static void offlineprogression$writeStamp(ServerWorld world, Chunk chunk, CallbackInfoReturnable<NbtCompound> cir) {
		try {
			NbtCompound nbt = cir.getReturnValue();
			if (nbt != null && chunk instanceof WorldChunk wc) {
				OfflineProgression.LEDGER.writeStamp(world, wc.getPos(), nbt);
			}
		} catch (Throwable t) {
			if (t instanceof Journal.CrashSimulationException crash) {
				throw crash;
			}
			OfflineProgression.LOGGER.error("Failed to write offlineprogression stamp for chunk {}; save continues",
					chunk.getPos(), t);
		}
	}

	@Inject(method = "deserialize", at = @At("HEAD"))
	private static void offlineprogression$readStamp(ServerWorld world, PointOfInterestStorage poiStorage, ChunkPos pos, NbtCompound nbt, CallbackInfoReturnable<ProtoChunk> cir) {
		try {
			if (nbt != null) {
				OfflineProgression.LEDGER.readStamp(world, pos, nbt);
			}
		} catch (Throwable t) {
			if (t instanceof Journal.CrashSimulationException crash) {
				throw crash;
			}
			OfflineProgression.LOGGER.error("Failed to read offlineprogression stamp for chunk {}", pos, t);
		}
	}
}
