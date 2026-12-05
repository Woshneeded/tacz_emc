# TaCZ&projectE Compat

**[中文](README.md) | English**

A Forge 1.20.1 mod that connects [TaCZ (Timeless and Classics Guns)](https://www.mcmod.cn/class/8490.html) guns, attachments and ammo to the EMC system of [ProjectE](https://www.mcmod.cn/class/1632.html).

- **Minecraft**: 1.20.1 / **Forge**: 47.x
- **Required**: ProjectE 1.0.0+, TaCZ 1.2.0+
- **Optional**: lrtactical (绿葡萄战术装备) 0.4.0+ — skipped automatically when absent
- **License**: MIT

---

## Features

1. **Automatic pricing** — On startup, every Gun Smith Table recipe is read and priced from the sum of its ingredient EMC. Works for the official gun pack and third-party packs (datapack form) alike. **Conversion recipes from the vanilla crafting table** (gun variants, attachment upgrade chains) are priced too.
2. **Decomposition learning** — Placing a fully configured gun (with attachments and loaded ammo) into the Transmutation Table also teaches each non-virtual installed attachment and the ammo type; a filled ammo box or ammo storage block (Ammo Storage Block) likewise teaches the empty container and every stored ammo type, so players can convert/replicate them individually afterwards. **Recipe-less attachments are physically returned to the player's inventory** instead of vanishing with the gun (they cannot be replicated, so a dead knowledge entry would be pointless).
3. **Runtime EMC recalculation** — Attachments and loaded bullets count toward a gun's live EMC; a filled ammo box is priced as "empty box + bullet count × per-bullet value"; an ammo storage block (iron/gold/diamond tiers) is priced as "empty storage + Σ(stored ammo count × unit value)".

## How it works

ProjectE computes EMC in two phases; this mod hooks one point in each:

```
┌─ Phase 1: startup EMC mapping ──────────────────────┐
│ TaczEmcMapper (implements ProjectE's IEMCMapper)    │
│  1. Pre-scan: collect every identity the Gun Smith   │
│     Table can produce                                │
│  2. Walk GunSmithTableRecipe and register edges:     │
│     ingredients -> output (the EMC graph)            │
│  3. Multi-option ingredients (e.g. "any log") are    │
│     grouped into a fake group                        │
│  4. Bare items (no NBT) get a fallback value of 1    │
└──────────────────────────────────────────────────────┘
┌─ Phase 2: at runtime ───────────────────────────────┐
│ TaczNbtProcessor (implements ProjectE's INBTProcessor)│
│  Look up the bare gun price by identity NBT, then    │
│  add attachment values + bullet count × unit price   │
│ TaczLearnEventHandler (PlayerAttemptLearnEvent)      │
│  Learning a configured gun also learns its parts     │
│  and ammo type, then syncs the client UI             │
└──────────────────────────────────────────────────────┘
```

### Core concepts (required reading before contributing)

#### 1. Identity NBT

TaCZ items are distinguished by NBT: every gun is the same item
`tacz:modern_kinetic_gun` with `{GunId:"tacz:ak47"}`; attachments are
`tacz:attachment{AttachmentId:"..."}`; ammo is `tacz:ammo{AmmoId:"..."}`.

ProjectE treats **different NBT as different EMC nodes**. Convention used here:
- **Identity NBT** = the minimal NBT that identifies the model (e.g. only `GunId`).
  Every EMC graph node is created and queried with identity NBT.
- **Persistent NBT** = what `getPersistentNBT()` returns (identity NBT), so players
  learn the *model*, not one specific configured instance.

Rule: **always use identity NBT when creating EMC nodes for TaCZ items**. Using full NBT
creates orphan nodes that can never receive a value.

#### 2. Multi-option ingredients and fake groups

Gun recipes often accept "any of 42 logs". `Ingredient.getItems()` expands to 42
candidates. ProjectE's own `CraftingMapper` handles this by creating an `NSSFake`
node and registering `candidate -> fake group` 1:1 conversions, so the fake group
takes the minimum EMC of all candidates. `TaczEmcMapper.convertIngredient()`
replicates that mechanism (see `BaseRecipeTypeMapper.handleRecipe` in ProjectE).

#### 3. Dead nodes (the biggest pitfall in this project)

ProjectE's graph rule: **a conversion can produce a value only when *every* ingredient
node has a value; if a single node is valueless, the whole conversion is silently
discarded (debug log only)**.

Failure seen during development: pre-installed attachments appeared as negative-count
ingredients (e.g. `-1 × heavy OEM stock`) while having no producing recipe — their EMC
node never gets a value (dead node), so the entire gun has no EMC. Note that the EMC a
player sees in-game comes from the **bare item node** (`tacz:attachment`), which is a
*different node* from the identity-NBT node used in the recipe.

Two defenses exist in `TaczEmcMapper`:
- **Pre-scan `producibleIds`**: a pre-installed attachment/ammo with no producing recipe
  is treated as 0-cost instead of being subtracted.
- **Skip self-referencing recipes**: recipes whose ingredients contain the same output
  item (e.g. "flamethrower + slime -> flamethrower" rework recipes) are skipped entirely,
  so their negative value cannot poison the output via ProjectE's "minimum conversion"
  rule.

#### 4. Virtual OEM attachments

OEM attachments shipped on guns carry the `VirtualOemAttachment` NBT tag and are worth
0 EMC: they are excluded from decomposition learning and from pre-install subtraction.

---

## Code map

| File | Responsibility | Hook |
|---|---|---|
| `TaczEmcMod.java` | Main class, logger only | Forge `@Mod` |
| `TaczEmcMapper.java` | Startup: write Gun Smith Table recipes into the EMC graph | ProjectE `@EMCMapper` |
| `TaczNbtProcessor.java` | Runtime: recompute EMC from installed parts/ammo; define persistent NBT | ProjectE `@NBTProcessor` |
| `TaczLearnEventHandler.java` | Decompose learning when a gun is learned | Forge `PlayerAttemptLearnEvent` |
| `LrtacticalIntegration.java` | Optional lrtactical identity NBT via reflection | see below |

## Third-party API quick reference (no need to dig through code)

### ProjectE (`moze_intel.projecte`)

| API | Package | Purpose |
|---|---|---|
| `IEMCMapper` + `@EMCMapper(requiredMods, priority)` | `api.mapper` | Register EMC conversions at startup. The annotation is mandatory; without it ProjectE will not instantiate the class |
| `IMappingCollector.addConversion(count, output, ingredients)` | `api.mapper.collector` | Register "ingredients -> output"; negative counts subtract. A conversion with a valueless ingredient is **silently dropped** (debug log `"Ignoring Recipe..."`) |
| `IMappingCollector.setValueBefore(nss, value)` | same | Assign a fixed value (takes precedence over conversions) |
| `NSSItem.createItem(item)` / `createItem(item, nbt)` | `api.nss` | EMC graph nodes. **Throws** for AIR/unregistered items (never returns null) |
| `NSSFake.create(name)` | `api.nss` | Create a virtual group node (fake group) |
| `INBTProcessor` + `@NBTProcessor` | `api.nbt` | Recalculate EMC from NBT at runtime (e.g. gun + bullets) |
| `EMCMappingHandler.getStoredEmcValue(info)` | `emc` (**internal package, not public API!**) | Read a computed EMC value. **Version coupling point**: if a ProjectE update moves this class, compilation breaks — switch to a public API or reflection |
| `PlayerAttemptLearnEvent` | `api.event` | Fired server-side when a player learns an item |
| `IKnowledgeProvider.addKnowledge / sync` | `api.capabilities` | Add knowledge and sync the client UI (UI will not refresh without sync). `ProjectEAPI.getTransmutationProxy()` is **deprecated** in ProjectE 1.0.1 (removal warning); migrate to the transmutation capability when it is removed |
| `ItemInfo.fromStack / fromItem / createStack` | `api` | Runtime representation of graph nodes |

### TaCZ (`com.tacz.guns`)

| API | Purpose |
|---|---|
| `IGun.getIGunOrNull(stack)` / `getGunId` / `getAttachment` / `getCurrentAmmoCount` / `hasBulletInBarrel` | Detect and read gun state |
| `IAmmo.getIAmmoOrNull` / `getAmmoId`, `IAttachment.getIAttachmentOrNull` / `getAttachmentId` | Detect and read ammo/attachment models |
| `IAmmoBox` + NBT `Level`/`AmmoCount`/`AmmoId`/`Creative` | Ammo boxes |
| `TimelessAPI.getCommonGunIndex(gunId)` → `CommonGunIndex.getGunData().getAmmoId()` | Gun data (ammo type) |
| `ModRecipe.GUN_SMITH_TABLE_CRAFTING.get()` + `RecipeManager.getAllRecipesFor(type)` | Enumerate all Gun Smith Table recipes |
| `GunSmithTableRecipe` | ⚠️ Pitfall: `getOutput()` returns a sample stack with count = 1; the real output count is in `getResult().getResult()` |
| `GunSmithTableIngredient.getIngredient().getItems()` | Expand multi-option ingredients |
| `ModItems.AMMO` | Generic ammo item (with `AmmoId` NBT) |
| NBT tag `VirtualOemAttachment` | Marks factory OEM attachments (written by TaCZ) |

### lrtactical (optional, reflection)

`IConsumable.of(stack)`/`getId`, `IMeleeWeapon...`, `IThrowable...`.
**Why reflection instead of imports**: lrtactical is an optional dependency; direct
imports would fail class loading on instances without it (Forge resolves all references
when a class is first loaded). `LrtacticalIntegration` uses `Class.forName` + reflection
and catches `ClassNotFoundException`.

---

## Build

```bash
./gradlew build          # requires JDK 17; output in build/libs/tacz_emc-<version>.jar
```

- **Dependency jars**: `libs/` is not committed. Put the ProjectE and TaCZ 1.20.1 jars
  into it before building (see `libs/README.txt`).
- `org.gradle.java.home` in `gradle.properties` is commented out — make sure JDK 17 is
  on PATH, or uncomment it and point to your JDK.
- `build.gradle` uses Aliyun/Tencent Cloud Maven mirrors (optimized for networks in
  mainland China). Feel free to trim them elsewhere, but keep the ForgeGradle-injected
  repositories (`minecraft.mavenizer`, `fg.forgeMaven`, `fg.minecraftLibsMaven`).

## Troubleshooting

1. **Mapping log**: search the startup log for `TaCZ EMC Mapper:` (mapped/skipped counts);
   look for `Pre-scan`, `has no recipe - treated as 0 EMC`, and
   `Skipping self-referencing recipe` to confirm the defenses are active.
2. **Dump the EMC graph**: set `dumpEverythingToFile = true` in
   `config/ProjectE/mapping.toml` to generate `config/ProjectE/mappingdump.json`
   (all conversions and fixed values). Note fake groups appear as `FAKE|<name>` in
   output positions and `NSSFAKE:/<name>` in ingredients — they are the same node.
   **This option slows startup; disable it after debugging.**
3. **An item has no EMC?** Check in order: ① whether its recipe was skipped (see logs);
   ② whether an ingredient is a dead node (no recipe/value); ③ whether another
   EMC-related mod (e.g. AutoEMC) overwrote the value — AutoEMC once overwrote this
   mod's results during development.

## Known limitations

- Replicating a fully configured gun with an Energy Condenser yields only the bare gun
  (ProjectE replicates graph nodes; an attachment combination is not a node). Copy the
  bare gun, attachments and ammo separately and assemble manually. Filled ammo boxes and
  ammo storage blocks behave the same way: replication yields the empty container, and
  the contents must be replicated and reloaded separately.
- Guns with no recipe at all (e.g. loot-only weapons) get no EMC — by design.
- "Pre-installed parts treated as 0-cost" applies only when the part has *no* recipe;
  a part with a recipe that is itself broken can still leave the gun without EMC
  (rare; check the logs).
- **Guns whose pre-installed contents are worth far more than their recipe materials get
  no EMC.** A few guns (e.g. the Type 46 flamethrower from the apocalypse pack) come with
  a large amount of priced content pre-loaded (80 fuel cans). The ProjectE solver then
  resolves the output to a negative value and drops the whole conversion — this is
  ProjectE's anti-arbitrage protection (dismantling the gun would be infinitely more
  profitable than its materials) and is correct behavior. This mod does not override it.
- Recipe-less attachments that are *already in the player's knowledge* do not trigger the
  return-to-inventory logic again on later decompositions (ProjectE's event only fires on
  first-time learning) — such a part vanishes with the gun.

## Authors and division of labor

**This project was written primarily by AI.** It is a collaboration experiment where a
human provides ideas and AI does the implementation:

- **Woshneeded** (GitHub) / **klammeer11** (MC百科) — project owner
  - All design ideas and requirements
  - In-game testing and verification
  - Bug discovery/reporting and participation in every investigation
  - Decision-making (fix approaches, licensing, etc.)
- **Claude Opus 5.5** (Anthropic) — core development
  - All code and build configuration
  - Diagnosed and fixed the deep EMC issues (dead nodes, fake groups, identity NBT, etc.)
- **GLM 5.3 Flash** (Z.ai) — debugging and documentation
  - Bug investigation, code review
  - Project documentation and attribution

## License

MIT License — anyone may use, modify and redistribute this mod (including modpacks);
**the only requirement is keeping the copyright notice in the LICENSE file** (attribution).
PRs are welcome: when adding support for new gun packs, reuse the identity NBT mechanism
and the pre-scan defenses to avoid reintroducing dead nodes.
