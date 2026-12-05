package com.klammeer11.tacz_emc;

import com.tacz.guns.api.TimelessAPI;
import com.tacz.guns.api.item.IAmmoBox;
import com.tacz.guns.api.item.IGun;
import com.tacz.guns.api.item.IAttachment;
import com.tacz.guns.api.item.attachment.AttachmentType;
import com.tacz.guns.block.AmmoStorageBlock;
import com.tacz.guns.init.ModItems;
import com.tacz.guns.resource.index.CommonGunIndex;
import moze_intel.projecte.api.ItemInfo;
import moze_intel.projecte.api.ProjectEAPI;
import moze_intel.projecte.api.capabilities.IKnowledgeProvider;
import moze_intel.projecte.api.event.PlayerAttemptLearnEvent;
import moze_intel.projecte.emc.EMCMappingHandler;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.eventbus.api.SubscribeEvent;
import net.minecraftforge.fml.common.Mod;

import java.util.ArrayList;
import java.util.List;

/**
 * Decomposition learning: when a player learns a configured gun (with attachments + loaded ammo)
 * in the transmutation table, automatically learn every component as its own item:
 * <ul>
 *   <li>each non-virtual installed attachment (identity NBT only),</li>
 *   <li>the ammo type the gun uses (one entry, regardless of loaded count).</li>
 * </ul>
 *
 * <p>Fires on the server whenever ProjectE's {@link PlayerAttemptLearnEvent} runs
 * (transmutation table / tablet learning). The gun itself is learned by ProjectE before
 * this handler runs; we only add the extra components.
 *
 * <p>Important: after adding knowledge server-side, {@link IKnowledgeProvider#sync}
 * must be called — otherwise the client UI won't show the new entries until re-login.
 */
@Mod.EventBusSubscriber(modid = TaczEmcMod.MOD_ID, bus = Mod.EventBusSubscriber.Bus.FORGE)
public class TaczLearnEventHandler {

    @SubscribeEvent
    public static void onPlayerAttemptLearn(PlayerAttemptLearnEvent event) {
        // Get the source item stack
        ItemStack sourceStack = event.getSourceInfo().createStack();

        // Collect components to learn
        List<ItemStack> componentsToLearn = new ArrayList<>();

        // Check if it's a TaCZ gun
        IGun gun = IGun.getIGunOrNull(sourceStack);
        if (gun != null) {
            ResourceLocation gunId = gun.getGunId(sourceStack);
            if (gunId == null) {
                return;
            }

            // Extract attachments
            extractAttachments(gun, sourceStack, event.getPlayer(), componentsToLearn);

            // Extract ammo
            extractAmmo(gun, sourceStack, gunId, componentsToLearn);
        } else if (sourceStack.getItem() instanceof IAmmoBox) {
            // Loaded ammo boxes decompose too: learning a filled box also learns its ammo type
            extractAmmoBoxContents(sourceStack, componentsToLearn);
        } else if (sourceStack.getItem() instanceof BlockItem blockItem && blockItem.getBlock() instanceof AmmoStorageBlock) {
            // Ammo storage blocks decompose: learning a filled storage also learns every stored ammo type
            extractAmmoStorageContents(sourceStack, componentsToLearn);
        } else {
            return; // Neither a gun nor an ammo box, nothing to do
        }

        // If no components, nothing to do
        if (componentsToLearn.isEmpty()) {
            return;
        }

        // Get player's knowledge provider.
        // ⚠️ getTransmutationProxy() is deprecated in ProjectE 1.0.1 (compiles with a
        // removal warning). If a future ProjectE removes it, obtain IKnowledgeProvider
        // via the transmutation capability on the player instead.
        IKnowledgeProvider knowledge = ProjectEAPI.getTransmutationProxy()
                .getKnowledgeProviderFor(event.getPlayer().getUUID());

        if (knowledge == null) {
            TaczEmcMod.LOGGER.warn("Failed to get knowledge provider for player {}",
                    event.getPlayer().getName().getString());
            return;
        }

        // Learn each component
        int learnedCount = 0;
        for (ItemStack component : componentsToLearn) {
            ItemInfo componentInfo = ItemInfo.fromStack(component);
            if (knowledge.addKnowledge(componentInfo)) {
                learnedCount++;
                TaczEmcMod.LOGGER.debug("Auto-learned component: {}", componentInfo);
            }
        }

        if (learnedCount > 0) {
            TaczEmcMod.LOGGER.info("Player {} learned {} components from {}",
                    event.getPlayer().getName().getString(), learnedCount, sourceStack.getItem());

            // Sync knowledge to client so UI updates immediately
            if (event.getPlayer() instanceof net.minecraft.server.level.ServerPlayer serverPlayer) {
                knowledge.sync(serverPlayer);
            }
        }
    }

    /**
     * Extract attachments from the gun:
     * <ul>
     *   <li>recipe-less attachments (identity node has no EMC value) are returned to the
     *       player's inventory — they would otherwise vanish with the gun and cannot be
     *       replicated (no recipe),</li>
     *   <li>attachments with a recipe are queued for knowledge learning.</li>
     * </ul>
     */
    private static void extractAttachments(IGun gun, ItemStack sourceStack, Player player,
                                           List<ItemStack> componentsToLearn) {
        for (AttachmentType type : AttachmentType.values()) {
            if (type == AttachmentType.NONE) {
                continue;
            }

            ItemStack attachment = gun.getAttachment(sourceStack, type);
            if (attachment == null || attachment.isEmpty()) {
                continue;
            }

            // Skip virtual OEM attachments
            CompoundTag attTag = attachment.getTag();
            if (attTag != null && attTag.getBoolean("VirtualOemAttachment")) {
                TaczEmcMod.LOGGER.debug("Skipping virtual OEM attachment: {}", type);
                continue;
            }

            // Extract attachment identity
            IAttachment iAtt = IAttachment.getIAttachmentOrNull(attachment);
            if (iAtt == null) {
                continue;
            }

            ResourceLocation attId = iAtt.getAttachmentId(attachment);
            if (attId == null) {
                continue;
            }

            // Create attachment stack with identity NBT only
            ItemStack attachmentStack = new ItemStack(attachment.getItem());
            CompoundTag identityNbt = new CompoundTag();
            identityNbt.putString("AttachmentId", attId.toString());
            attachmentStack.setTag(identityNbt);

            long identityValue = EMCMappingHandler.getStoredEmcValue(ItemInfo.fromStack(attachmentStack));
            if (identityValue > 0) {
                componentsToLearn.add(attachmentStack);
                TaczEmcMod.LOGGER.debug("Extracted attachment: {} ({})", attId, type);
            } else {
                // Recipe-less: the physical part would vanish with the gun and can never be
                // replicated — hand it back instead of teaching a dead knowledge entry.
                returnToPlayer(player, attachment);
                TaczEmcMod.LOGGER.info("Recipe-less attachment {} returned to player inventory", attId);
            }
        }
    }

    /**
     * Extract ammo from the gun and add it to the components list.
     */
    private static void extractAmmo(IGun gun, ItemStack sourceStack, ResourceLocation gunId,
                                    List<ItemStack> componentsToLearn) {
        // Get total ammo count (magazine + chamber)
        int ammoCount = gun.getCurrentAmmoCount(sourceStack);
        if (gun.hasBulletInBarrel(sourceStack)) {
            ammoCount += 1;
        }

        if (ammoCount <= 0) {
            return; // No ammo to extract
        }

        // Get gun data to extract ammo ID
        CommonGunIndex gunIndex = TimelessAPI.getCommonGunIndex(gunId).orElse(null);
        if (gunIndex == null) {
            TaczEmcMod.LOGGER.warn("Failed to get gun index for {}", gunId);
            return;
        }

        ResourceLocation ammoId = gunIndex.getGunData().getAmmoId();
        if (ammoId == null) {
            return;
        }

        // Create ammo stack with identity NBT
        ItemStack ammoStack = new ItemStack(ModItems.AMMO.get());
        CompoundTag identityNbt = new CompoundTag();
        identityNbt.putString("AmmoId", ammoId.toString());
        ammoStack.setTag(identityNbt);

        // Only learn ammo types that have a price - recipe-less ammo is a consumable
        // that vanishes with the gun; teaching a dead knowledge entry adds no value.
        long identityValue = EMCMappingHandler.getStoredEmcValue(ItemInfo.fromStack(ammoStack));
        if (identityValue <= 0) {
            TaczEmcMod.LOGGER.debug("Recipe-less ammo {} not learned (vanishes with the gun)", ammoId);
            return;
        }

        componentsToLearn.add(ammoStack);
        TaczEmcMod.LOGGER.debug("Extracted ammo: {} (count: {})", ammoId, ammoCount);
    }

    /**
     * A loaded ammo box decomposes into: the ammo type it contains (one entry,
     * regardless of the loaded count). The box itself is learned by ProjectE
     * (identity NBT = {@code {Level}}), this handler only adds the bullets.
     */
    private static void extractAmmoBoxContents(ItemStack sourceStack, List<ItemStack> componentsToLearn) {
        CompoundTag tag = sourceStack.getTag();
        if (tag == null) {
            return;
        }

        // Creative boxes hold infinite ammo - nothing meaningful to learn
        if (tag.getBoolean("Creative") || tag.getBoolean("AllTypeCreative")) {
            return;
        }

        int ammoCount = tag.getInt("AmmoCount");
        String ammoIdStr = tag.getString("AmmoId");
        if (ammoCount <= 0 || ammoIdStr.isEmpty()) {
            return;
        }

        ResourceLocation ammoId = ResourceLocation.tryParse(ammoIdStr);
        if (ammoId == null) {
            return;
        }

        // Create ammo stack with identity NBT
        ItemStack ammoStack = new ItemStack(ModItems.AMMO.get());
        CompoundTag identityNbt = new CompoundTag();
        identityNbt.putString("AmmoId", ammoId.toString());
        ammoStack.setTag(identityNbt);

        // Only learn priced ammo types - recipe-less ammo would be a dead knowledge entry.
        if (EMCMappingHandler.getStoredEmcValue(ItemInfo.fromStack(ammoStack)) <= 0) {
            TaczEmcMod.LOGGER.debug("Recipe-less ammo box content {} not learned", ammoId);
            return;
        }

        componentsToLearn.add(ammoStack);
        TaczEmcMod.LOGGER.debug("Extracted ammo box contents: {} (count: {})", ammoId, ammoCount);
    }

    /**
     * A filled ammo storage block decomposes into: the empty storage itself (learned by
     * ProjectE as the bare block item) plus every stored ammo type (one entry each,
     * regardless of stored counts). NBT format mirrors AmmoStorageBlockItem:
     * {@code tag.BlockEntityTag.Entries = [ {Stack: <full ammo stack>}, ... ]}.
     */
    private static void extractAmmoStorageContents(ItemStack sourceStack, List<ItemStack> componentsToLearn) {
        CompoundTag tag = sourceStack.getTag();
        if (tag == null) {
            return;
        }

        CompoundTag beTag = tag.getCompound("BlockEntityTag");
        if (!beTag.contains("Entries")) {
            return;
        }

        ListTag entries = beTag.getList("Entries", 10);
        for (int i = 0; i < entries.size(); i++) {
            String ammoId = entries.getCompound(i).getCompound("Stack").getCompound("tag").getString("AmmoId");
            if (ammoId.isEmpty()) {
                continue;
            }

            ResourceLocation id = ResourceLocation.tryParse(ammoId);
            if (id == null) {
                continue;
            }

            ItemStack ammoStack = new ItemStack(ModItems.AMMO.get());
            CompoundTag identityNbt = new CompoundTag();
            identityNbt.putString("AmmoId", id.toString());
            ammoStack.setTag(identityNbt);

            // Only learn priced ammo types - recipe-less ammo would be a dead knowledge entry.
            if (EMCMappingHandler.getStoredEmcValue(ItemInfo.fromStack(ammoStack)) <= 0) {
                TaczEmcMod.LOGGER.debug("Recipe-less ammo storage content {} not learned", id);
                continue;
            }

            componentsToLearn.add(ammoStack);
            TaczEmcMod.LOGGER.debug("Extracted ammo storage content: {}", id);
        }
    }

    /**
     * Add an item stack to the player's inventory; drops it on the ground if full.
     */
    private static void returnToPlayer(Player player, ItemStack stack) {
        if (!player.getInventory().add(stack)) {
            player.drop(stack, false);
        }
    }
}