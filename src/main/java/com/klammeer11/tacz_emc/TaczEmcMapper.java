package com.klammeer11.tacz_emc;

import com.electronwill.nightconfig.core.file.CommentedFileConfig;
import com.tacz.guns.api.TimelessAPI;
import com.tacz.guns.api.item.IAmmo;
import com.tacz.guns.api.item.IAmmoBox;
import com.tacz.guns.api.item.IAttachment;
import com.tacz.guns.api.item.IGun;
import com.tacz.guns.api.item.attachment.AttachmentType;
import com.tacz.guns.crafting.GunSmithTableIngredient;
import com.tacz.guns.crafting.GunSmithTableRecipe;
import com.tacz.guns.init.ModItems;
import com.tacz.guns.init.ModRecipe;
import com.tacz.guns.resource.index.CommonGunIndex;
import moze_intel.projecte.api.mapper.IEMCMapper;
import moze_intel.projecte.api.mapper.collector.IMappingCollector;
import moze_intel.projecte.api.nss.NSSItem;
import moze_intel.projecte.api.nss.NormalizedSimpleStack;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.ReloadableServerResources;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.item.crafting.RecipeType;

import java.util.*;

/**
 * Startup-time EMC mapper: converts every Gun Smith Table recipe into a ProjectE
 * conversion edge (ingredients -> output) so guns/ammo/attachments get priced EMC.
 *
 * <p>Workflow (see README.md "核心概念" for the full rationale):
 * <ol>
 *   <li>Pre-scan all recipes to collect every producible identity (gun/ammo/attachment ID).</li>
 *   <li>Register one conversion per recipe. Pre-installed attachments/ammo on the output gun
 *       are subtracted with negative ingredient counts — but ONLY if they are themselves
 *       producible; otherwise they would be dead nodes (valueless) and silently invalidate
 *       the whole conversion inside ProjectE's graph solver.</li>
 *   <li>Multi-option ingredients (e.g. "any of 42 logs") are grouped into a NSSFake node,
 *       mirroring ProjectE's own CraftingMapper behaviour (see BaseRecipeTypeMapper).</li>
 *   <li>Self-referencing recipes (output item also appears as ingredient, e.g. rework recipes)
 *       are skipped entirely: they can yield negative EMC which poisons the output via
 *       ProjectE's "minimum conversion value" rule.</li>
 *   <li>Bare items (no NBT) get a fallback value of 1 via setValueBefore.</li>
 * </ol>
 *
 * <p>The {@code @EMCMapper} annotation is mandatory — without it ProjectE will not
 * instantiate this class. {@code requiredMods = "tacz"} defers loading until TaCZ is present.
 */
@moze_intel.projecte.api.mapper.EMCMapper(requiredMods = "tacz", priority = 100)
public class TaczEmcMapper implements IEMCMapper<NormalizedSimpleStack, Long> {

    @Override
    public String getName() {
        return "TaCZGunSmithTableMapper";
    }

    @Override
    public String getDescription() {
        return "Maps TaCZ gun smith table recipes to EMC values";
    }

    @Override
    public void addMappings(IMappingCollector<NormalizedSimpleStack, Long> collector,
                           CommentedFileConfig config,
                           ReloadableServerResources resources,
                           RegistryAccess registryAccess,
                           ResourceManager resourceManager) {

        var recipeManager = resources.getRecipeManager();
        var recipeType = ModRecipe.GUN_SMITH_TABLE_CRAFTING.get();

        Set<Item> taczItems = new HashSet<>();
        // Track fake groups: keyed by the identity strings of their option set,
        // with the concrete candidate stacks kept for the reverse conversions
        Map<List<String>, NormalizedSimpleStack> fakeGroups = new HashMap<>();
        Map<NormalizedSimpleStack, List<ItemStack>> fakeGroupOptions = new HashMap<>();
        int mapped = 0;
        int skipped = 0;

        // Pre-scan: collect all identities producible by gun smith table recipes.
        // A pre-installed attachment/ammo without any recipe is a dead node in the EMC graph
        // (it can never receive a value), which would invalidate the whole gun recipe.
        // Those are treated as 0-cost instead of subtracting from the ingredient cost.
        Set<String> producibleIds = new HashSet<>();
        for (GunSmithTableRecipe recipe : recipeManager.getAllRecipesFor(recipeType)) {
            try {
                recipe.init();
            } catch (Exception e) {
                continue;
            }
            ItemStack out = recipe.getResult().getResult();
            if (out.isEmpty()) {
                continue;
            }
            CompoundTag idTag = extractIdentityNbt(out);
            if (idTag != null) {
                producibleIds.add(idTag.toString());
            }
        }
        TaczEmcMod.LOGGER.info("Pre-scan found {} producible identities from gun smith table", producibleIds.size());

        // In 1.20.1, getAllRecipesFor returns List<T> directly, not List<RecipeHolder<T>>
        for (GunSmithTableRecipe recipe : recipeManager.getAllRecipesFor(recipeType)) {
            // Initialize the recipe to populate lazy fields
            try {
                recipe.init();
            } catch (Exception e) {
                TaczEmcMod.LOGGER.warn("Failed to initialize recipe {}: {}", recipe.getId(), e.getMessage());
                skipped++;
                continue;
            }

            // TaCZ API pitfall: getOutput() returns a sample stack whose count is always 1.
            // The real output count lives in getResult().getResult() (e.g. 50 rounds of 9mm).
            ItemStack output = recipe.getResult().getResult();
            if (output.isEmpty()) {
                skipped++;
                continue;
            }

            // Extract identity NBT for this output
            CompoundTag identityNbt = extractIdentityNbt(output);
            if (identityNbt == null) {
                TaczEmcMod.LOGGER.debug("Skipping recipe {} - no identity NBT", recipe.getId());
                skipped++;
                continue;
            }

            // Track this item for fallback value
            taczItems.add(output.getItem());

            // Skip self-referencing / ambiguous recipes. Judged at IDENTITY level, not item level:
            // TaCZ packs share one item for all guns/ammo/attachments, so item-level checks would
            // wrongly kill legit upgrade chains (mag_1 -> mag_2) and "material ammo -> bullet" recipes.
            //   - candidate identity == output identity  -> true self-reference ("itself + stuff -> itself")
            //   - candidate is bare (no identity) of the same item -> "any variant" material, unpriceable
            //   - candidate with a DIFFERENT identity (base gun, lower mag tier, material ammo) -> legit
            if (isSelfReferencing(
                    recipe.getInputs().stream().map(GunSmithTableIngredient::getIngredient).collect(java.util.stream.Collectors.toList()),
                    output, identityNbt)) {
                TaczEmcMod.LOGGER.info("Skipping self-referencing recipe {} (output identity appears bare or identical in ingredients)", recipe.getId());
                skipped++;
                continue;
            }

            // Create NSS key with identity NBT
            NSSItem outputKey = NSSItem.createItem(output.getItem(), identityNbt);

            // Build ingredient map
            Map<NormalizedSimpleStack, Integer> ingredients = new HashMap<>();
            for (GunSmithTableIngredient gsIngredient : recipe.getInputs()) {
                Ingredient vanillaIngredient = gsIngredient.getIngredient();
                int count = gsIngredient.getCount();

                // Convert vanilla Ingredient to NSS - returns single item or creates fake group for multi-option
                convertIngredient(vanillaIngredient, count, ingredients, fakeGroups, fakeGroupOptions);
            }

            if (ingredients.isEmpty()) {
                TaczEmcMod.LOGGER.warn("Recipe {} has no valid ingredients", recipe.getId());
                skipped++;
                continue;
            }

            // Handle preinstalled attachments and ammo: subtract their value from base gun cost
            handlePreinstalledContents(output, ingredients, producibleIds);

            // Add the conversion: output * count -> ingredients
            int outputCount = output.getCount();
            collector.addConversion(outputCount, outputKey, ingredients);
            mapped++;

            // Check if this is one of the problematic recipes that need detailed logging
            String recipeId = recipe.getId().toString();
            boolean needsDetailedLog = recipeId.contains("mg0815") || recipeId.contains("chauchat") ||
                                      recipeId.contains("lewis") || recipeId.contains("f_faust") ||
                                      recipeId.contains("ef46") || recipeId.contains("syringe");

            // Log with info level for ammo to help diagnose EMC calculation issues
            if (identityNbt.contains("AmmoId")) {
                TaczEmcMod.LOGGER.info("Mapped ammo recipe {}: {} (AmmoId: {}) x{} from {} ingredients",
                        recipe.getId(), output.getItem(), identityNbt.getString("AmmoId"),
                        outputCount, ingredients.size());
            } else if (needsDetailedLog) {
                TaczEmcMod.LOGGER.info("Mapped recipe {}: {} x{} from {} ingredients",
                        recipe.getId(), outputKey, outputCount, ingredients.size());
                // Output detailed ingredient list
                TaczEmcMod.LOGGER.info("  Recipe {} ingredients:", recipe.getId());
                for (Map.Entry<NormalizedSimpleStack, Integer> entry : ingredients.entrySet()) {
                    TaczEmcMod.LOGGER.info("    - {} x{}", entry.getKey(), entry.getValue());
                }
            } else {
                TaczEmcMod.LOGGER.debug("Mapped recipe {}: {} x{} from {} ingredients",
                        recipe.getId(), outputKey, outputCount, ingredients.size());
            }
        }

        // Set fallback value for bare items
        // This ensures that guns/ammo/attachments with NBT can be processed
        for (Item item : taczItems) {
            collector.setValueBefore(NSSItem.createItem(item), 1L);
        }

        // The ammo box is crafted in a vanilla crafting table (ProjectE's own
        // CraftingMapper prices its {Level:N} variants), so it never appears in
        // gun smith table recipes and is missing from taczItems above. Without a
        // bare-item value, ProjectE's getEmcValue returns 0 *before* running any
        // NBT processor for a loaded ammo box (exact NBT node missing, bare item
        // missing) — loaded boxes then show no EMC at all.
        collector.setValueBefore(NSSItem.createItem(ModItems.AMMO_BOX.get()), 1L);

        // Second pass: vanilla crafting recipes whose output is a TaCZ item.
        // Gun packs use plain crafting tables for "rework" recipes (e.g. sfms:tcg5 -> tcg5ich),
        // attachment upgrade chains and some ammo recipes. ProjectE's own CraftingMapper
        // prices those under FULL-NBT output nodes, which never match a player's actual stack —
        // identity-NBT conversions registered here make them resolvable by our NBTProcessor.
        scanVanillaCraftingRecipes(collector, recipeManager, registryAccess, taczItems, fakeGroups, fakeGroupOptions);

        // Add conversions for fake groups (multi-option ingredients)
        for (Map.Entry<NormalizedSimpleStack, List<ItemStack>> entry : fakeGroupOptions.entrySet()) {
            NormalizedSimpleStack fakeGroup = entry.getKey();
            List<ItemStack> options = entry.getValue();

            // Log the fake group options for debugging
            TaczEmcMod.LOGGER.info("Fake group {} contains {} options:", fakeGroup, options.size());
            for (ItemStack option : options) {
                TaczEmcMod.LOGGER.info("  - {}", option.getItem());
            }

            // Add a 1:1 conversion from fake group to each option.
            // Options keep their identity NBT so the value flows into the correct variant node.
            for (ItemStack option : options) {
                Map<NormalizedSimpleStack, Integer> optionMap = new HashMap<>();
                optionMap.put(createNodeFor(option), 1);
                collector.addConversion(1, fakeGroup, optionMap);
            }
        }

        TaczEmcMod.LOGGER.info("TaCZ EMC Mapper: mapped {} recipes, skipped {}, {} unique items, {} fake groups",
                mapped, skipped, taczItems.size(), fakeGroups.size());
    }

    /**
     * Extract identity-only NBT from a TaCZ item stack.
     * This is the minimal NBT needed to identify the specific gun/ammo/attachment.
     */
    private CompoundTag extractIdentityNbt(ItemStack stack) {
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

        // Check if it's an ammo box (empty boxes can be crafted)
        if (stack.getItem() instanceof IAmmoBox ammoBox) {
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

    /**
     * Convert a vanilla Ingredient to NSS entries and add to the ingredients map.
     *
     * <p>Material nodes MUST carry identity NBT when the candidate is a TaCZ item:
     * gun packs like Cyber Armorer specify materials as {@code forge:partial_nbt}
     * (e.g. {@code tacz:ammo{AmmoId:"...:material_2"}}). Dropping that NBT would collapse
     * every ammo/attachment/gun variant onto one bare node with a meaningless fallback
     * value of 1, badly underpricing recipes.
     *
     * <p>For multi-option ingredients, creates a fake group NSS and tracks it for later
     * conversion registration. Groups are keyed by identity string so variants of the same
     * item (different NBT) stay distinct.
     */
    private void convertIngredient(Ingredient ingredient, int count, Map<NormalizedSimpleStack, Integer> ingredients,
                                   Map<List<String>, NormalizedSimpleStack> fakeGroups,
                                   Map<NormalizedSimpleStack, List<ItemStack>> fakeGroupOptions) {
        ItemStack[] stacks = ingredient.getItems();
        if (stacks.length == 0) {
            return;
        }

        if (stacks.length == 1) {
            // Single option - add directly, preserving identity NBT when present
            NSSItem item = createNodeFor(stacks[0]);
            ingredients.merge(item, count, Integer::sum);
        } else {
            // Multi-option - create or reuse fake group, deduplicated by identity string
            Map<String, ItemStack> uniqueOptions = new LinkedHashMap<>();
            for (ItemStack candidate : stacks) {
                CompoundTag identity = extractIdentityNbt(candidate);
                String key = net.minecraftforge.registries.ForgeRegistries.ITEMS.getKey(candidate.getItem())
                        + "#" + (identity == null ? "" : identity);
                uniqueOptions.putIfAbsent(key, candidate);
            }

            List<String> optionKeys = new ArrayList<>(uniqueOptions.keySet());
            NormalizedSimpleStack fakeGroup = fakeGroups.get(optionKeys);
            if (fakeGroup == null) {
                // Create a new fake group with a descriptive name
                String groupName = "multi_option_" + fakeGroups.size();
                fakeGroup = moze_intel.projecte.api.nss.NSSFake.create(groupName);
                fakeGroups.put(optionKeys, fakeGroup);
                fakeGroupOptions.put(fakeGroup, new ArrayList<>(uniqueOptions.values()));
            }

            // Add the fake group to this recipe's ingredients
            ingredients.merge(fakeGroup, count, Integer::sum);
        }
    }

    /**
     * Identity-level self-reference / ambiguity check shared by both scan passes.
     *   - candidate identity == output identity  -> true self-reference ("itself + stuff -> itself")
     *   - candidate is bare (no identity) of the same item -> "any variant" material, unpriceable
     *   - candidate with a DIFFERENT identity (base gun, lower mag tier, material ammo) -> legit
     */
    private boolean isSelfReferencing(java.util.List<Ingredient> ingredients, ItemStack output, CompoundTag outputIdentity) {
        for (Ingredient ingredient : ingredients) {
            for (ItemStack candidate : ingredient.getItems()) {
                CompoundTag candidateIdentity = extractIdentityNbt(candidate);
                if (candidateIdentity != null && candidateIdentity.equals(outputIdentity)) {
                    return true;
                }
                if (candidateIdentity == null && candidate.getItem() == output.getItem()) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Second scan pass: vanilla crafting recipes producing TaCZ items.
     *
     * <p>Gun packs register plain crafting-table recipes for gun reworks (e.g.
     * {@code sfms:tcg5 -> sfms:tcg5ich}), attachment upgrade chains and some ammo recipes.
     * ProjectE's own CraftingMapper prices those under FULL-NBT output nodes, which never
     * match a player's actual stack — identity-NBT conversions registered here make them
     * resolvable by our NBTProcessor.
     *
     * <p>Exclusions mirroring the gun smith table pass: self-referencing recipes, and
     * ammo boxes (theirs is handled by CraftingMapper's {Level:N} pricing plus the
     * bare-item fallback — a rework recipe must not re-price the {Level:N} node).
     */
    private void scanVanillaCraftingRecipes(IMappingCollector<NormalizedSimpleStack, Long> collector,
                                            RecipeManager recipeManager,
                                            RegistryAccess registryAccess,
                                            Set<Item> taczItems,
                                            Map<List<String>, NormalizedSimpleStack> fakeGroups,
                                            Map<NormalizedSimpleStack, List<ItemStack>> fakeGroupOptions) {
        int mapped = 0;
        int skipped = 0;

        for (Recipe<?> recipe : recipeManager.getAllRecipesFor(RecipeType.CRAFTING)) {
            try {
                ItemStack output = recipe.getResultItem(registryAccess);
                if (output.isEmpty()) {
                    continue;
                }

                CompoundTag identityNbt = extractIdentityNbt(output);
                if (identityNbt == null) {
                    continue; // not a TaCZ item — CraftingMapper already owns these
                }

                if (output.getItem() instanceof IAmmoBox) {
                    skipped++; // never re-price the {Level:N} node from rework recipes
                    continue;
                }

                if (isSelfReferencing(recipe.getIngredients(), output, identityNbt)) {
                    TaczEmcMod.LOGGER.info("Skipping self-referencing crafting recipe {}", recipe.getId());
                    skipped++;
                    continue;
                }

                Map<NormalizedSimpleStack, Integer> ingredients = new HashMap<>();
                for (Ingredient ingredient : recipe.getIngredients()) {
                    convertIngredient(ingredient, 1, ingredients, fakeGroups, fakeGroupOptions);
                }
                if (ingredients.isEmpty()) {
                    skipped++;
                    continue;
                }

                collector.addConversion(output.getCount(), NSSItem.createItem(output.getItem(), identityNbt), ingredients);
                taczItems.add(output.getItem());
                mapped++;

                TaczEmcMod.LOGGER.info("Mapped crafting recipe {}: {} x{} from {} ingredients",
                        recipe.getId(), NSSItem.createItem(output.getItem(), identityNbt), output.getCount(), ingredients.size());
            } catch (Exception e) {
                skipped++;
                TaczEmcMod.LOGGER.warn("Failed to process crafting recipe {}: {}", recipe.getId(), e.getMessage());
            }
        }

        TaczEmcMod.LOGGER.info("TaCZ crafting recipe scan: mapped {}, skipped {}", mapped, skipped);
    }

    /**
     * Build the EMC graph node for a material candidate: identity NBT for TaCZ /
     * lrtactical items, bare item for everything else (vanilla materials).
     */
    private NSSItem createNodeFor(ItemStack candidate) {
        CompoundTag identity = extractIdentityNbt(candidate);
        if (identity != null) {
            return NSSItem.createItem(candidate.getItem(), identity);
        }
        return NSSItem.createItem(candidate.getItem());
    }

    /**
     * Handle preinstalled attachments and ammo on gun outputs.
     * Subtracts their values from the ingredient cost (using negative counts).
     * Components without any producing recipe are treated as 0 EMC instead:
     * their identity node can never receive a value in the EMC graph, and a
     * valueless ingredient invalidates the whole conversion in ProjectE.
     */
    private void handlePreinstalledContents(ItemStack output, Map<NormalizedSimpleStack, Integer> ingredients, Set<String> producibleIds) {
        IGun gun = IGun.getIGunOrNull(output);
        if (gun == null) {
            return;
        }

        ResourceLocation gunId = gun.getGunId(output);
        if (gunId == null) {
            return;
        }

        // Check each attachment slot
        for (AttachmentType type : AttachmentType.values()) {
            if (type == AttachmentType.NONE) {
                continue;
            }

            ItemStack attachment = gun.getAttachment(output, type);
            if (attachment == null || attachment.isEmpty()) {
                continue;
            }

            // Check if this is a virtual OEM attachment
            CompoundTag attTag = attachment.getTag();
            if (attTag != null && attTag.getBoolean("VirtualOemAttachment")) {
                continue; // Virtual attachments are worth 0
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

            // Create identity NBT for this attachment
            CompoundTag identityNbt = new CompoundTag();
            identityNbt.putString("AttachmentId", attId.toString());

            // If nothing can produce this attachment, its graph node has no EMC value.
            // Subtracting a valueless node would invalidate the whole gun conversion,
            // so treat the pre-installed attachment as 0-cost instead.
            if (!producibleIds.contains(identityNbt.toString())) {
                TaczEmcMod.LOGGER.info("Pre-installed attachment {} on {} has no recipe - treated as 0 EMC", attId, gunId);
                continue;
            }

            NSSItem attKey = NSSItem.createItem(attachment.getItem(), identityNbt);

            // Add with negative count to subtract its value
            ingredients.merge(attKey, -1, Integer::sum);
        }

        // Handle preinstalled ammo
        int ammoCount = gun.getCurrentAmmoCount(output);
        boolean hasBulletInBarrel = gun.hasBulletInBarrel(output);
        if (hasBulletInBarrel) {
            ammoCount++;
        }

        if (ammoCount > 0) {
            // Look up gun data to find ammo type
            CommonGunIndex gunIndex = TimelessAPI.getCommonGunIndex(gunId).orElse(null);
            if (gunIndex != null) {
                ResourceLocation ammoId = gunIndex.getGunData().getAmmoId();
                if (ammoId != null) {
                    // Create identity NBT for the ammo
                    CompoundTag ammoIdentityNbt = new CompoundTag();
                    ammoIdentityNbt.putString("AmmoId", ammoId.toString());

                    // Same rule as attachments: no recipe means no value in the EMC graph,
                    // so pre-installed ammo without a recipe is treated as 0-cost.
                    if (!producibleIds.contains(ammoIdentityNbt.toString())) {
                        TaczEmcMod.LOGGER.info("Pre-installed ammo {} on {} has no recipe - treated as 0 EMC", ammoId, gunId);
                        return;
                    }

                    NSSItem ammoKey = NSSItem.createItem(ModItems.AMMO.get(), ammoIdentityNbt);

                    // Add with negative count to subtract ammo value
                    ingredients.merge(ammoKey, -ammoCount, Integer::sum);
                }
            }
        }
    }
}
