package com.klammeer11.tacz_emc;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.fml.ModList;

/**
 * Optional integration with the lrtactical mod (绿葡萄战术装备).
 *
 * <p>All lrtactical classes are accessed via reflection ({@code Class.forName} + method handles)
 * instead of direct imports, because lrtactical is an OPTIONAL dependency: on instances where
 * it is not installed, direct references would fail class loading as soon as this class is
 * touched. {@link ModList#isLoaded} plus reflective calls keep the mod loadable without it.
 * If lrtactical ever becomes a hard dependency, these can be replaced with plain imports.
 *
 * <p>Extracts identity NBT ({@code ConsumableId} / {@code MeleeWeaponId} / {@code ThrowableId})
 * so lrtactical items get the same identity-node treatment as TaCZ guns (see TaczEmcMapper).
 */
public class LrtacticalIntegration {

    private static final boolean LRTACTICAL_LOADED = ModList.get().isLoaded("lrtactical");

    /**
     * Check if lrtactical is loaded.
     */
    public static boolean isLoaded() {
        return LRTACTICAL_LOADED;
    }

    /**
     * Extract identity NBT from lrtactical items.
     * Returns null if the item is not a lrtactical item or if lrtactical is not loaded.
     */
    public static CompoundTag extractIdentityNbt(ItemStack stack) {
        if (!LRTACTICAL_LOADED) {
            return null;
        }

        try {
            return extractIdentityNbtInternal(stack);
        } catch (Throwable e) {
            TaczEmcMod.LOGGER.warn("Failed to extract lrtactical identity NBT: {}", e.getMessage());
            return null;
        }
    }

    private static CompoundTag extractIdentityNbtInternal(ItemStack stack) {
        // Check for consumable
        try {
            Class<?> consumableClass = Class.forName("me.xjqsh.lrtactical.api.item.IConsumable");
            Object consumable = consumableClass.getMethod("of", ItemStack.class).invoke(null, stack);
            if (consumable != null) {
                ResourceLocation id = (ResourceLocation) consumableClass.getMethod("getId", ItemStack.class).invoke(consumable, stack);
                if (id != null) {
                    CompoundTag nbt = new CompoundTag();
                    nbt.putString("ConsumableId", id.toString());
                    return nbt;
                }
            }
        } catch (ClassNotFoundException e) {
            // lrtactical not loaded despite ModList check
            return null;
        } catch (Exception e) {
            // Method not found or invocation failed
        }

        // Check for melee weapon
        try {
            Class<?> meleeClass = Class.forName("me.xjqsh.lrtactical.api.item.IMeleeWeapon");
            Object melee = meleeClass.getMethod("of", ItemStack.class).invoke(null, stack);
            if (melee != null) {
                ResourceLocation id = (ResourceLocation) meleeClass.getMethod("getId", ItemStack.class).invoke(melee, stack);
                if (id != null) {
                    CompoundTag nbt = new CompoundTag();
                    nbt.putString("MeleeWeaponId", id.toString());
                    return nbt;
                }
            }
        } catch (Exception e) {
            // Method not found or invocation failed
        }

        // Check for throwable
        try {
            Class<?> throwableClass = Class.forName("me.xjqsh.lrtactical.api.item.IThrowable");
            Object throwable = throwableClass.getMethod("of", ItemStack.class).invoke(null, stack);
            if (throwable != null) {
                ResourceLocation id = (ResourceLocation) throwableClass.getMethod("getId", ItemStack.class).invoke(throwable, stack);
                if (id != null) {
                    CompoundTag nbt = new CompoundTag();
                    nbt.putString("ThrowableId", id.toString());
                    return nbt;
                }
            }
        } catch (Exception e) {
            // Method not found or invocation failed
        }

        return null;
    }
}
