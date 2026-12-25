package dev.idlemod.offlineprogression.mixin;

import net.minecraft.block.entity.LootableContainerBlockEntity;
import net.minecraft.util.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Loot-table containers generate their contents lazily with world RNG when first accessed by a
 * hopper. A non-null lootTableId therefore makes the container an unsupported endpoint.
 */
@Mixin(LootableContainerBlockEntity.class)
public interface LootableContainerBlockEntityAccessor {
	@Accessor("lootTableId")
	Identifier offlineprogression$lootTableId();

	@Accessor("lootTableSeed")
	long offlineprogression$lootTableSeed();
}
