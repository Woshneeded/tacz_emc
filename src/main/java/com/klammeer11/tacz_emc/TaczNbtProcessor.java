package com.klammeer11.tacz_emc;

import com.tacz.guns.api.TimelessAPI;
import com.tacz.guns.api.item.IAmmo;
import com.tacz.guns.api.item.IAmmoBox;
import com.tacz.guns.api.item.IAttachment;
import com.tacz.guns.api.item.IGun;
import com.tacz.guns.api.item.attachment.AttachmentType;
import com.tacz.guns.block.AmmoStorageBlock;
import com.tacz.guns.init.ModItems;
import com.tacz.guns.resource.index.CommonGunIndex;
import moze_intel.projecte.api.ItemInfo;
import moze_intel.projecte.api.nbt.INBTProcessor;
import moze_intel.projecte.emc.EMCMappingHandler;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;

/**
 * Runtime EMC recalculation for TaCZ items (implements ProjectE's INBTProcessor).
 *
 * <p>ProjectE prices EMC graph nodes built from <b>identity NBT</b> only
 * (e.g. {@code {GunId:"tacz:ak47"}} — see TaczEmcMapper). A stack actually held by a player
 * carries much more NBT (installed attachments, loaded ammo, ammo box contents), so ProjectE
 * calls {@link #recalculateEMC} whenever it needs the live value of such a stack.
 * This class resolves the identity-only node's price and adds attachments + bullet count.
 *
 * <p>{@link #getPersistentNBT} strips a stack down to its identity NBT, which is what
 * players "learn" in the transmutation table — one learned entry per gun/ammo/attachment model.
 *
 * <p>⚠️ Version coupling: {@code EMCMappingHandler.getStoredEmcValue} lives in ProjectE's
 * <b>internal</b> {@code emc} package, not the public {@code api} package. A ProjectE update
 * that moves this class will break compilation — replace it with a public API or reflection then.
 */
@moze_intel.projecte.api.nbt.NBTProcessor(priority = 100, requiredMods = "tacz")
public class TaczNbtProcessor implements INBTProcessor {

    @Override
    public String getName() {
        return "TaCZNBTProcessor";
    }

    @Override
    public String getDescription() {
        return "Processes TaCZ gun/ammo/attachment NBT for EMC calculation";
    }

    @Override
    public long recalculateEMC(ItemInfo info, long currentEmc) throws ArithmeticException {
        ItemStack stack = info.createStack();

        // Check if it's a gun
        IGun gun = IGun.getIGunOrNull(stack);
        if (gun != null) {
            return calculateGunEmc(stack, gun, info);
        }

        // Check if it's an ammo box
        if (stack.getItem() instanceof IAmmoBox) {
            return calculateAmmoBoxEmc(stack, info);
        }

        // Check if it's an ammo storage block item (carried with contents, shulker-box style)
        if (stack.getItem() instanceof BlockItem blockItem && blockItem.getBlock() instanceof AmmoStorageBlock) {
            return calculateAmmoStorageEmc(stack, currentEmc);
        }

        // Attachments, ammo and lrtactical items: price by their identity node.
        // Items with a recipe have their identity node valued by the mapper (real price);
        // recipe-less items resolve to 0 here, which ProjectE treats as "no EMC" —
        // preventing the 1-EMC exploit for recipe-less attachments/ammo.
        CompoundTag identity = getPersistentNBT(info);
        if (identity == null) {
            return currentEmc;
        }
        return EMCMappingHandler.getStoredEmcValue(ItemInfo.fromItem(stack.getItem(), identity));
    }

    private long calculateGunEmc(ItemStack stack, IGun gun, ItemInfo info) {
        // Start with base gun value (identity-only NBT lookup)
        CompoundTag identityNbt = new CompoundTag();
        ResourceLocation gunId = gun.getGunId(stack);
        if (gunId == null) {
            return 0;
        }
        identityNbt.putString("GunId", gunId.toString());
        ItemInfo baseInfo = ItemInfo.fromItem(stack.getItem(), identityNbt);
        long baseValue = EMCMappingHandler.getStoredEmcValue(baseInfo);

        if (baseValue <= 0) {
            return 0;
        }

        long totalValue = baseValue;

        // Add attachment values
        for (AttachmentType type : AttachmentType.values()) {
            if (type == AttachmentType.NONE) {
                continue;
            }

            ItemStack attachment = gun.getAttachment(stack, type);
            if (attachment == null || attachment.isEmpty()) {
                continue;
            }

            // Skip virtual OEM attachments
            CompoundTag attTag = attachment.getTag();
            if (attTag != null && attTag.getBoolean("VirtualOemAttachment")) {
                continue;
            }

            // Look up attachment value
            IAttachment iAtt = IAttachment.getIAttachmentOrNull(attachment);
            if (iAtt == null) {
                continue;
            }

            ResourceLocation attId = iAtt.getAttachmentId(attachment);
            if (attId == null) {
                continue;
            }

            CompoundTag attIdentityNbt = new CompoundTag();
            attIdentityNbt.putString("AttachmentId", attId.toString());
            ItemInfo attInfo = ItemInfo.fromItem(attachment.getItem(), attIdentityNbt);
            long attValue = EMCMappingHandler.getStoredEmcValue(attInfo);

            if (attValue > 0) {
                totalValue = Math.addExact(totalValue, attValue);
            }
        }

        // Add ammo value
        int ammoCount = gun.getCurrentAmmoCount(stack);
        boolean hasBulletInBarrel = gun.hasBulletInBarrel(stack);
        if (hasBulletInBarrel) {
            ammoCount++;
        }

        if (ammoCount > 0) {
            // Look up gun data to find ammo type
            CommonGunIndex gunIndex = TimelessAPI.getCommonGunIndex(gunId).orElse(null);
            if (gunIndex != null) {
                ResourceLocation ammoId = gunIndex.getGunData().getAmmoId();
                if (ammoId != null) {
                    // Look up per-bullet EMC value
                    CompoundTag ammoIdentityNbt = new CompoundTag();
                    ammoIdentityNbt.putString("AmmoId", ammoId.toString());
                    ItemInfo ammoInfo = ItemInfo.fromItem(ModItems.AMMO.get(), ammoIdentityNbt);
                    long perBulletValue = EMCMappingHandler.getStoredEmcValue(ammoInfo);

                    if (perBulletValue > 0) {
                        totalValue = Math.addExact(totalValue, Math.multiplyExact(perBulletValue, ammoCount));
                    }
                }
            }
        }

        return totalValue;
    }

    private long calculateAmmoBoxEmc(ItemStack stack, ItemInfo info) {
        CompoundTag tag = stack.getTag();
        if (tag == null) {
            TaczEmcMod.LOGGER.info("[AmmoBoxEMC] no tag -> returning 0");
            return 0;
        }

        // Creative boxes are worth 0
        if (tag.getBoolean("Creative") || tag.getBoolean("AllTypeCreative")) {
            TaczEmcMod.LOGGER.info("[AmmoBoxEMC] creative box -> returning 0");
            return 0;
        }

        // Get base box value (identity-only NBT with Level only)
        int level = tag.getInt("Level");
        CompoundTag identityNbt = new CompoundTag();
        identityNbt.putInt("Level", level);

        ItemInfo baseInfo = ItemInfo.fromItem(stack.getItem(), identityNbt);
        long baseValue = EMCMappingHandler.getStoredEmcValue(baseInfo);
        TaczEmcMod.LOGGER.info("[AmmoBoxEMC] level={}, baseValue={}, fullNBT={}", level, baseValue, tag);

        if (baseValue <= 0) {
            TaczEmcMod.LOGGER.info("[AmmoBoxEMC] baseValue<=0 -> returning 0");
            return 0;
        }

        // Get ammo count
        int ammoCount = tag.getInt("AmmoCount");
        if (ammoCount <= 0) {
            TaczEmcMod.LOGGER.info("[AmmoBoxEMC] ammoCount={} -> returning baseValue {}", ammoCount, baseValue);
            return baseValue;
        }

        // Look up per-bullet value
        String ammoIdStr = tag.getString("AmmoId");
        if (ammoIdStr.isEmpty()) {
            TaczEmcMod.LOGGER.info("[AmmoBoxEMC] empty AmmoId -> returning baseValue {}", baseValue);
            return baseValue;
        }

        CompoundTag ammoIdentityNbt = new CompoundTag();
        ammoIdentityNbt.putString("AmmoId", ammoIdStr);
        ItemInfo ammoInfo = ItemInfo.fromItem(ModItems.AMMO.get(), ammoIdentityNbt);
        long perBulletValue = EMCMappingHandler.getStoredEmcValue(ammoInfo);
        TaczEmcMod.LOGGER.info("[AmmoBoxEMC] ammoId={}, count={}, perBullet={} (query: tacz:ammo{})",
                ammoIdStr, ammoCount, perBulletValue, ammoIdentityNbt);

        if (perBulletValue > 0) {
            long total = Math.addExact(baseValue, Math.multiplyExact(perBulletValue, ammoCount));
            TaczEmcMod.LOGGER.info("[AmmoBoxEMC] -> returning {}", total);
            return total;
        }

        TaczEmcMod.LOGGER.info("[AmmoBoxEMC] perBullet<=0 -> returning baseValue {}", baseValue);
        return baseValue;
    }

    /**
     * Strip runtime NBT down to identity-only NBT. ProjectE stores learned knowledge
     * per (item, persistent NBT) pair, so this makes every player learn the *model*
     * (e.g. bare AK-47) instead of the exact configured instance they picked up.
     * The live EMC of a configured gun is produced by recalculateEMC at query time.
     */
    /**
     * Live EMC of a carried ammo storage block: base (empty) value plus every stored
     * ammo type priced by its unit value × stored count.
     *
     * <p>NBT format (verified against TaCZ 1.2.0 AmmoStorageBlockItem):
     * {@code tag.BlockEntityTag.Entries = [ {Stack: <full ammo stack>, Count: <long>}, ... ]}
     * — Count is the real stored amount (may exceed a single stack's max size).
     *
     * <p>The base value is the caller-provided {@code currentEmc}, which NBTManager has
     * already resolved to the bare block item's price (the crafting-table recipe value
     * of the empty storage, per material tier). No bare-item fallback is registered by
     * our mapper — ProjectE's own CraftingMapper prices the empty storages, and a
     * setValueBefore here would override that real price with an arbitrary constant.
     */
    private long calculateAmmoStorageEmc(ItemStack stack, long currentEmc) {
        CompoundTag tag = stack.getTag();
        if (tag == null) {
            return currentEmc;
        }

        CompoundTag beTag = tag.getCompound("BlockEntityTag");
        if (!beTag.contains("Entries")) {
            TaczEmcMod.LOGGER.info("[AmmoStorageEMC] no Entries -> returning base {}", currentEmc);
            return currentEmc;
        }

        ListTag entries = beTag.getList("Entries", 10);
        long total = currentEmc;

        for (int i = 0; i < entries.size(); i++) {
            CompoundTag entry = entries.getCompound(i);
            CompoundTag ammoStackTag = entry.getCompound("Stack");
            String ammoId = ammoStackTag.getCompound("tag").getString("AmmoId");
            long count = entry.getLong("Count");

            if (ammoId.isEmpty() || count <= 0) {
                continue;
            }

            CompoundTag ammoIdentity = new CompoundTag();
            ammoIdentity.putString("AmmoId", ammoId);
            ItemInfo ammoInfo = ItemInfo.fromItem(ModItems.AMMO.get(), ammoIdentity);
            long perBullet = EMCMappingHandler.getStoredEmcValue(ammoInfo);
            TaczEmcMod.LOGGER.info("[AmmoStorageEMC] ammoId={}, count={}, perBullet={} (query: tacz:ammo{})",
                    ammoId, count, perBullet, ammoIdentity);

            if (perBullet > 0) {
                total = Math.addExact(total, Math.multiplyExact(perBullet, count));
            }
        }

        TaczEmcMod.LOGGER.info("[AmmoStorageEMC] -> returning {}", total);
        return total;
    }

    @Override
    public CompoundTag getPersistentNBT(ItemInfo info) {
        ItemStack stack = info.createStack();

        // Check if it's a gun
        IGun gun = IGun.getIGunOrNull(stack);
        if (gun != null) {
            ResourceLocation gunId = gun.getGunId(stack);
            if (gunId != null) {
                CompoundTag nbt = new CompoundTag();
                nbt.putString("GunId", gunId.toString());
                return nbt;
            }
        }

        // Check if it's ammo
        IAmmo ammo = IAmmo.getIAmmoOrNull(stack);
        if (ammo != null) {
            ResourceLocation ammoId = ammo.getAmmoId(stack);
            if (ammoId != null) {
                CompoundTag nbt = new CompoundTag();
                nbt.putString("AmmoId", ammoId.toString());
                return nbt;
            }
        }

        // Check if it's an attachment
        IAttachment attachment = IAttachment.getIAttachmentOrNull(stack);
        if (attachment != null) {
            ResourceLocation attId = attachment.getAttachmentId(stack);
            if (attId != null) {
                CompoundTag nbt = new CompoundTag();
                nbt.putString("AttachmentId", attId.toString());
                return nbt;
            }
        }

        // Check if it's an ammo box
        if (stack.getItem() instanceof IAmmoBox) {
            CompoundTag tag = stack.getTag();
            if (tag != null && tag.contains("Level")) {
                CompoundTag nbt = new CompoundTag();
                nbt.putInt("Level", tag.getInt("Level"));
                return nbt;
            }
        }

        // Check for lrtactical items
        CompoundTag lrtNbt = LrtacticalIntegration.extractIdentityNbt(stack);
        if (lrtNbt != null) {
            return lrtNbt;
        }

        return null;
    }

    @Override
    public boolean hasPersistentNBT() {
        return true;
    }

    @Override
    public boolean usePersistentNBT() {
        return true;
    }
}
