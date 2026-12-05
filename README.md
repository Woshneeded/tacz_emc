# TaCZ&projectE兼容 (TaCZ&projectE Compat)

**中文 | [English](README_EN.md)**

让 [TaCZ 枪械工坊（Timeless and Classics Guns）](https://www.mcmod.cn/class/4794.html) 的枪械、配件、弹药与 [等价交换重制版（ProjectE）](https://www.mcmod.cn/class/1632.html) 的 EMC 系统兼容的 Forge 1.20.1 模组。

- **Minecraft**: 1.20.1 / **Forge**: 47.x
- **必需依赖**: ProjectE 1.0.0+、TaCZ 1.2.0+
- **可选依赖**: lrtactical（绿葡萄战术装备）0.4.0+ —— 未安装时相关代码自动跳过
- **License**: MIT

---

## 功能

1. **自动 EMC 定价**：启动时读取所有枪械工作台配方，按"材料 EMC 总和"推算每把枪、每个配件、每种弹药的价格。官方枪包和第三方枪包（数据包形式）一律适用。**普通工作台的改造配方**（如枪型变体、配件升级链）同样会定价。
2. **分解学习**：把一把满配满弹的枪放进转化桌时，除了枪本身，还会自动学习枪上每个（非虚拟）配件和所用弹药；装了子弹的弹匣盒、装了多种弹药的弹药库（Ammo Storage Block）同样会学习空容器与全部弹种。**没有配方的配件会实物退回背包**（无法复制，留在知识里也没意义），不会随枪白白消失。
3. **运行时 EMC 重算**：枪上配件和弹匣里的子弹会实时计入该枪的 EMC 值；弹匣盒（Ammo Box）按"空盒 + 内含子弹数 × 单价"计价；弹药库（铁/金/钻石三档）按"空库 + 各弹种数量 × 单发价之和"计价。

## 工作原理

ProjectE 的 EMC 计算分两个阶段，本模组各挂钩一个：

```
┌─ 阶段一：启动时 EMC 映射 ──────────────────────────┐
│ TaczEmcMapper (实现 ProjectE 的 IEMCMapper 接口)     │
│  1. 预扫描：收集所有"枪械工作台能产出"的物品身份      │
│  2. 遍历 GunSmithTableRecipe，注册转换关系：          │
│     材料清单 → 产物（EMC 图中的边）                   │
│  3. 多选项材料（如"任意木头"）打包成 fake group       │
│  4. 为裸物品（无 NBT）设置兜底值 1 EMC                │
└──────────────────────────────────────────────────────┘
┌─ 阶段二：游戏运行时 ────────────────────────────────┐
│ TaczNbtProcessor (实现 ProjectE 的 INBTProcessor)    │
│  用"身份 NBT"查裸枪价格，再加配件价 + 子弹数×单价     │
│ TaczLearnEventHandler (监听 PlayerAttemptLearnEvent) │
│  玩家学到带配件的枪 → 自动学习各配件与弹药并同步 UI   │
└──────────────────────────────────────────────────────┘
```

### 核心概念（接手前必读）

#### 1. 身份 NBT（Identity NBT）

TaCZ 的物品靠 NBT 区分型号：所有枪都是同一个物品 `tacz:modern_kinetic_gun`，
靠 `{GunId:"tacz:ak47"}` 区分；配件是 `tacz:attachment{AttachmentId:"..."}`；
弹药是 `tacz:ammo{AmmoId:"..."}`。

ProjectE 把**不同 NBT 视为不同的 EMC 节点**。所以本模组约定：
- **身份 NBT** = 仅含型号 ID 的最小 NBT（如只放 `GunId`）。EMC 图中所有节点都用身份 NBT 建立和查询。
- **持久 NBT** = `getPersistentNBT()` 返回身份 NBT，这样玩家学习的是"型号"而不是某个具体配件组合的实例。

规则：**任何时候为 TaCZ 物品建立 EMC 节点，都必须用身份 NBT**。用完整 NBT 会创建一个永远拿不到值的孤儿节点。

#### 2. 多选项材料与 fake group

枪械配方常允许"42 种木头中任意一种"这类材料。TaCZ 的 `Ingredient.getItems()`
会展开成 42 个候选。ProjectE 官方 `CraftingMapper` 对这种情况的做法是创建一个
`NSSFake` 虚拟节点，并为每个候选注册 `候选 → fake group` 的 1:1 转换，
使 fake group 自动取所有候选中的最低 EMC。本模组的 `TaczEmcMapper.convertIngredient()`
复刻了这一机制（对照 ProjectE 源码 `BaseRecipeTypeMapper.handleRecipe`）。

#### 3. 孤岛节点问题（本项目踩过最大的坑）

ProjectE 的图算法规则：**一条转换的所有材料节点都有值，产物才能获得值；
只要有一个节点无值，整条转换作废（静默，仅 debug 日志）**。

曾出现的故障：枪械配方中"预装配件"以负数材料出现（如 `-1 × 重型OEM枪托`），
而该配件没有任何配方能产出它 → 它的 EMC 节点永远无值（孤岛）→ 依赖它的整把枪没有 EMC。
注意：玩家在游戏里看到的该配件 EMC 来自**裸物品节点**（`tacz:attachment`），
和配方里的**身份 NBT 节点**不是同一个节点——"游戏里查得到 EMC"不代表"图里有值"。

因此本模组定下两条防线（见 `TaczEmcMapper`）：
- **预扫描 producibleIds**：预装配件/弹药若没有任何枪械工作台配方能产出，不产生负数材料，视为 0 成本。
- **跳过自指配方**：材料中出现与产物相同的物品的配方（如"喷射器+粘液球→喷射器"的改装配方）
  整条跳过，防止其算出的负值经"取最小转换值"毒化产物 EMC。

#### 4. 虚拟 OEM 配件（VirtualOemAttachment）

TaCZ 出厂自带在枪上的 OEM 配件带 `VirtualOemAttachment` NBT 标签，视为 0 成本：
不参与分解学习，也不参与预装扣减。

---

## 代码导览

| 文件 | 职责 | 挂载点 |
|---|---|---|
| `TaczEmcMod.java` | 主类，仅初始化 Logger | Forge `@Mod` |
| `TaczEmcMapper.java` | 启动时把枪械工作台配方写入 EMC 图 | ProjectE `@EMCMapper` 注解 |
| `TaczNbtProcessor.java` | 运行时按枪内配件/弹药重算 EMC；定义持久 NBT | ProjectE `@NBTProcessor` 注解 |
| `TaczLearnEventHandler.java` | 学习枪时自动分解学习配件与弹药 | Forge 事件 `PlayerAttemptLearnEvent` |
| `LrtacticalIntegration.java` | 可选模组 lrtactical 的身份 NBT 提取 | 反射调用（原因见下） |

## 使用的第三方 API 速查（不用再去翻代码）

### ProjectE（`moze_intel.projecte`）

| API | 位置 | 用途 |
|---|---|---|
| `IEMCMapper` + `@EMCMapper(requiredMods, priority)` | `api.mapper` | 启动期注册 EMC 转换。注解是必需的，缺了 ProjectE 不会实例化本类 |
| `IMappingCollector.addConversion(count, output, ingredients)` | `api.mapper.collector` | 注册"材料→产物"转换；负数数量表示扣减。材料含无值节点时整条转换被**静默丢弃**（仅 debug 日志 `"Ignoring Recipe..."`） |
| `IMappingCollector.setValueBefore(nss, value)` | 同上 | 给节点设固定值（优先于转换计算） |
| `NSSItem.createItem(item)` / `createItem(item, nbt)` | `api.nss` | EMC 图节点。物品未注册或为 AIR 时**抛异常**而非返回 null |
| `NSSFake.create(name)` | `api.nss` | 创建虚拟组节点（fake group） |
| `INBTProcessor` + `@NBTProcessor` | `api.nbt` | 运行时按 NBT 重算 EMC（如枪+子弹） |
| `EMCMappingHandler.getStoredEmcValue(info)` | `emc`（**内部包，非公开 API！**） | 查询已算出的 EMC 值。**版本耦合点**：ProjectE 升级若移动此类会编译失败，届时需改用公开 API 或反射 |
| `PlayerAttemptLearnEvent` | `api.event` | 玩家在转化桌学习物品时触发（服务端） |
| `IKnowledgeProvider.addKnowledge / sync` | `api.capabilities` | 给玩家添加知识并同步到客户端 UI（不 sync 则界面不刷新）。获取方式 `ProjectEAPI.getTransmutationProxy()` 在 ProjectE 1.0.1 中**已弃用**（编译有移除警告），升级 ProjectE 时需改走玩家身上的转化 capability |
| `ItemInfo.fromStack / fromItem / createStack` | `api` | EMC 图节点的运行时表示 |

### TaCZ（`com.tacz.guns`）

| API | 用途 |
|---|---|
| `IGun.getIGunOrNull(stack)` / `getGunId` / `getAttachment` / `getCurrentAmmoCount` / `hasBulletInBarrel` | 判定与读取枪械状态 |
| `IAmmo.getIAmmoOrNull` / `getAmmoId`、`IAttachment.getIAttachmentOrNull` / `getAttachmentId` | 判定与读取弹药/配件型号 |
| `IAmmoBox` + NBT `Level`/`AmmoCount`/`AmmoId`/`Creative` | 弹匣盒 |
| `TimelessAPI.getCommonGunIndex(gunId)` → `CommonGunIndex.getGunData().getAmmoId()` | 查枪械数据（所用弹药型号） |
| `ModRecipe.GUN_SMITH_TABLE_CRAFTING.get()` + `RecipeManager.getAllRecipesFor(type)` | 枚举所有枪械工作台配方 |
| `GunSmithTableRecipe` | ⚠️ 坑：`getOutput()` 返回数量恒为 1 的样本堆；**真实产出数量在 `getResult().getResult()`** |
| `GunSmithTableIngredient.getIngredient().getItems()` | 展开多选项材料为候选堆 |
| `ModItems.AMMO` | 弹药通用物品（配合 `AmmoId` NBT） |
| NBT 标签 `VirtualOemAttachment` | 标记出厂 OEM 配件（ TaCZ 内部写入） |

### lrtactical（可选，反射调用）

`IConsumable.of(stack)`/`getId`、`IMeleeWeapon...`、`IThrowable...`。
**为什么用反射而不是 import**：lrtactical 是可选依赖，若直接 import 其类，
未安装该模组的实例上类加载会崩溃（Forge 在类首次加载时解析所有引用）。
`LrtacticalIntegration` 内部用 `Class.forName` + 反射，并捕获 `ClassNotFoundException`。

---

## 构建

```bash
./gradlew build          # 需要 JDK 17，产物在 build/libs/tacz_emc-<version>.jar
```

- **依赖 jar**：`libs/` 目录不放 git 里，构建前请把 ProjectE 与 TaCZ 的 1.20.1 jar 放入该目录
  （详见 `libs/README.txt`）。
- `gradle.properties` 里 `org.gradle.java.home` 默认注释——确保 JDK 17 在 PATH，或取消注释指向本机 JDK。
- `build.gradle` 配置了阿里云/腾讯云 Maven 镜像（国内网络优化），海外环境可按需删减，
  但必须保留 ForgeGradle 注入的 `minecraft.mavenizer`、`fg.forgeMaven`、`fg.minecraftLibsMaven`。

## 排障指南

1. **EMC 映射日志**：启动日志搜 `TaCZ EMC Mapper:`——输出 mapped/skipped 统计；
   搜 `Pre-scan`、`has no recipe - treated as 0 EMC`、`Skipping self-referencing recipe` 看防线生效情况。
2. **图内转换导出**：`config/ProjectE/mapping.toml` 里 `dumpEverythingToFile = true`
   会生成 `config/ProjectE/mappingdump.json`（所有转换与固定值）。注意 output 里的 fake group
   显示为 `FAKE|<名称>`，而 ingredients 里显示为 `NSSFAKE:/<名称>`，两者是同一节点。
   **该选项影响启动性能，排障完记得关。**
3. **某物品没 EMC？** 依序检查：① 它的配方是否被本模组跳过（看日志）② 配方材料里是否有
   无配方/无值节点（孤岛）③ 是否被其他 EMC 类模组（如 AutoEMC）覆盖——本项目开发时
   AutoEMC 曾以错误值覆盖本模组结果。

## 已知限制

- 能量凝聚器复制满配枪时只产出裸枪（ProjectE 按 EMC 图节点复制，配件组合无法作为一个节点复制）——设计如此：请分别复制裸枪、配件与弹药后自行组装。装了子弹的弹匣盒、装了弹药的弹药库同理，复制出的是空容器，内容物需分别复制后重装。
- 没有任何配方的枪械（如某些战利品箱专属武器）不会有 EMC，这是机制使然。
- **预装物价值远超配方材料价的枪不会有 EMC**：个别枪械（如启示录枪包的 46 型火焰喷射器）配方里预装了大量带价格的内容物（80 罐燃料），其价值远超配方材料。此时 ProjectE 的求解器会算出负值并整条丢弃——这是 ProjectE 的防套利机制（卖枪比卖材料亏太多，反向拆解能无限套利），属于正确行为，本模组不做干预。
- "预装件视为 0 成本"仅在预装件完全无配方时生效；若预装件有配方但其配方自身断链，枪仍会无 EMC（极少见，看日志定位）。
- 已在知识中登记过的无配方配件，再次出现在待分解的枪上时不会触发本模组的弹回逻辑（ProjectE 的事件只对首次学习触发）——该配件会随枪一起消失。

## 作者与分工

**本项目主要由 AI 编写完成。** 这是人类提出想法、AI 负责实现的一次协作实践：

- **Woshneeded**（GitHub） / **klammeer11**（MC百科）—— 项目所有者
  - 提出全部设计想法与需求
  - 游戏内测试、验证功能
  - 发现并报告 bug，参与每个问题的排查讨论
  - 决策取舍（如修复方案、许可选择）
- **Claude Opus 5.5**（Anthropic）—— 核心开发
  - 撰写全部代码与构建配置
  - 定位并修复 EMC 计算的各类深层问题（孤岛节点、fake group、身份 NBT 等）
- **GLM 5.3 Flash**（Z.ai）—— 调试与文档
  - 参与 bug 排查与代码审查
  - 撰写项目文档与署名整理

## License

MIT License——任何人可以自由使用、修改、再分发（包括整合包），**唯一要求是保留 LICENSE 文件中的版权声明**（即署名）。欢迎 PR：新增枪包适配时请优先复用身份 NBT 机制与预扫描防线，避免再次引入孤岛节点。
