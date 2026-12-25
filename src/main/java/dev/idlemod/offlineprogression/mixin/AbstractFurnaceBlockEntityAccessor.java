package dev.idlemod.offlineprogression.mixin;

import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.inventory.Inventory;
import net.minecraft.item.ItemStack;
import net.minecraft.recipe.AbstractCookingRecipe;
import net.minecraft.recipe.RecipeManager;
import net.minecraft.util.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * Access to AbstractFurnaceBlockEntity state needed for quiescence detection and exact journal
 * overlay restoration.
 * Yarn 1.20.1: package-private fields burnTime/cookTime, private field matchGetter,
 * private final recipesUsed, protected method getFuelTime(ItemStack) (overridden by
 * BlastFurnace/Smoker, invoked virtually).
 */
@Mixin(AbstractFurnaceBlockEntity.class)
public interface AbstractFurnaceBlockEntityAccessor {
	@Accessor("burnTime")
	int offlineprogression$burnTime();

	@Accessor("cookTime")
	int offlineprogression$cookTime();

	@Accessor("matchGetter")
	RecipeManager.MatchGetter<Inventory, ? extends AbstractCookingRecipe> offlineprogression$matchGetter();

	@Accessor("recipesUsed")
	Object2IntOpenHashMap<Identifier> offlineprogression$recipesUsed();

	@Invoker("getFuelTime")
	int offlineprogression$getFuelTime(ItemStack stack);
}
