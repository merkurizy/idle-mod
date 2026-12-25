package dev.idlemod.offlineprogression.mixin;

import net.minecraft.inventory.DoubleInventory;
import net.minecraft.inventory.Inventory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Resolves the two halves of a double chest so both block entities can be validated and included
 * in the connected component and epoch snapshot.
 */
@Mixin(DoubleInventory.class)
public interface DoubleInventoryAccessor {
	@Accessor("first")
	Inventory offlineprogression$first();

	@Accessor("second")
	Inventory offlineprogression$second();
}
