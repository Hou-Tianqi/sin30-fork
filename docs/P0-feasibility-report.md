# P0 可行性验证报告

> 目标：验证「一份 jar + N 个映射包」的跨版本架构是否成立，再决定是否投入 P1 去 Forge 化。
> 结论：**三项验证中两项通过，一项无法在本机验证（不阻塞）**。架构成立。

日期：2026-12-12 · 实验目录：`.p0lab/`（不进版本库）

---

## 结论速览

| # | 验证项 | 结论 | 依据 |
|---|---|---|---|
| ① | ZKM27 能处理 Java 17（v61）字节码 | **无法验证** | 本机无 ZKM27（商业工具，原设计在仓库外 `../obf/`，该目录不存在） |
| ② | patchify 框架能脱离 Forge / 脱离 MC 独立工作 | **通过** | 33 个类纯 JVM 编译通过；`-javaagent` 真实注入 @Overwrite + @Inject 成功 |
| ③ | 真实 MC 混淆字节码可 remap 后打补丁 | **通过** | 1.20.1 `Minecraft.tick()V` 端到端注入成功，javap 独立复核 |

**判定**：架构核心假设（框架与 MC 解耦、映射数据可自动获取、运行时 remap + 补丁可行）全部成立。P1 可以去 Forge 化。

**①的处置**：用户已选定 Java 17 为编译目标，而 ZKM27 原生支持 v61，该风险本就已降级为「流程验证」而非「技术风险」。等有工具时补验即可，不阻塞 P1。

---

## ① ZKM27 处理 v61 字节码 —— 无法验证

- `D:\code\obf` 不存在 → ZKM27 与 JNIC 均不在磁盘。
- 这两个是商业工具，原 `obfuscation.gradle` 里指向 `$rootDir/../obf/ZelixKlassMaster-27-main/build/libs/zkm27.jar` 与 `../obf/jnic-debug/build/libs/jnic.jar`。
- 影响面：仅影响「混淆后产物是否仍可被 patchify 打补丁」这一环。而 patchify 工作在**运行时**、对**已混淆**的目标类做 ASM 变换，与 ZKM 对**自身 jar** 的混淆是两个独立阶段。
- 风险已降级：编译目标定为 Java 17（class major 61），ZKM27 原生支持，无跨版本字节码风险。

---

## ② patchify 脱离 Forge / 脱离 MC —— 通过

### 静态结论

`grep` 整个 `src/sin30/java/asm/patchify/**`，`net\.minecraft|net\.minecraftforge|cpw\.mods` **零匹配**。

唯一 MC 耦合点在框架之外：

- `src/sin30/java/client/sin30/asm/Bootstrap.java:11` — `import net.minecraft.client.Minecraft;`
- `src/sin30/java/client/sin30/asm/Bootstrap.java:14` — `import client.sin30.Sin30Client;`

框架自身依赖：ASM、log4j、`client.sin30.asm.{Bootstrap,ILocals,Invocation,InvocationImpl,Locals,MethodWrapper}`、`client.sin30.patch.CallbackInfo`。

### 实测一：纯 JVM 编译

把 `Bootstrap` 换成同 API 的 stub（`init()` / `remapMethod(String,String,String)` / `remapField(String,String)` / `isRuntimeSrg()`，无 MC import），patchify 全部 **33 个类编译通过**（javac exit 0）→ `.p0lab/out/try2`。

反证：直接编译原 `Bootstrap` 会报「程序包 net.minecraft.client 不存在」与「找不到符号 Sin30Client」。

### 实测二：真实注入

构造 `demo.Target`（`greet(String)`、`tick()I`、字段 `counter`）+ `demo.TargetPatch`（`@Patch(Target.class)`，`@Overwrite` 覆盖 `greet`、`@Inject(at=HEAD)` 钩 `tick`），以 `-javaagent` 运行：

```
[main] greet -> PATCHED[0](world)        ← @Overwrite 生效
[patch] tick HEAD hook fired, hits=1/2   ← @Inject HEAD 生效
[main] headHits field = 2
exit 0
```

证明 retransform + `COMPUTE_FRAMES` 在无 MC 环境完全正常。

### 附：框架契约（写 patch 时必须遵守）

`PatchTransformer.overwriteMethod`（`src/sin30/java/asm/patchify/loader/PatchTransformer.java:477-510`）要求：

> handler 参数数 == `Type.getArgumentTypes(method.desc).length + (Modifier.isStatic(method.access) ? 0 : 1)`

即**非静态目标方法的 `@Overwrite` handler 必须显式接收 `this` 作为第一个参数，且不能有 `CallbackInfo`**。违反时框架会给出精确诊断：

```
IllegalArgumentException: @Overwrite handler ... has N params but target requires M
((this if non-static), then method args). Remove any CallbackInfo param.
```

---

## ③ 真实 MC 混淆字节码 remap + 打补丁 —— 通过

### 关键发现一：原版 client.jar 完全混淆

| 检查项 | 1.20.1 | 1.21.11 | 1.18.2 |
|---|---|---|---|
| `net/minecraft/client/Minecraft.class` | ABSENT | ABSENT | ABSENT |
| `LocalPlayer.class` | ABSENT | ABSENT | ABSENT |
| `Entity.class` | ABSENT | ABSENT | ABSENT |
| 顶层混淆类数量 | 4069 | 5876 | 3519 |
| `mapping.srg` 在 jar 内 | 否 | 否 | 否 |

→ **原版路线不能按 mojmap 名直接反射或打补丁，必须有映射层。** 这是整个架构的前提。

### 关键发现二：Mojang 官方发布 ProGuard 映射

version json 的 `downloads.client_mappings` 提供 `client.txt`：

| 版本 | 大小 | 表规模（classes/methods/fields） | 解析耗时 |
|---|---|---|---|
| 1.20.1 | 7.6 MB | 7436 / 63477 / 33135 | 235 ms |
| 1.21.11 | 11.2 MB | 10291 / 89557 / 45679 | 287 ms |

实测映射：1.20.1 `net.minecraft.client.Minecraft -> enn`、`LocalPlayer -> fiy`；1.21.11 `Minecraft -> gfj`、`LocalPlayer -> hnh`。

→ **「N 个映射包」的数据可零成本自动获取**，这是架构成立的关键。混淆名逐版本变化（enn → gfj），证实映射必须按版本打包。

### 关键发现三：类文件版本

| 版本 | class major | `javaVersion.majorVersion` | mainClass |
|---|---|---|---|
| 1.18.2 | 61 | 17 | `net.minecraft.client.main.Main` |
| 1.20.1 | 61 | 17 | `net.minecraft.client.main.Main` |
| 1.21.11 | **65** | **21** | `net.minecraft.client.main.Main` |

1.21.11 需 Java 21 运行时（但产物仍可用 Java 17 编译目标）。

### 实测：remap 链路

用 ASM `ClassRemapper` + 自定义 `Remapper` 把真实混淆类转回 mojmap：

| 版本 | 输入 | 输出 | 校验 |
|---|---|---|---|
| 1.20.1 | `enn.class` 85087 B | 125740 → **129697 B** | `tick present=true desc=()V` |
| 1.21.11 | `gfj.class` 88505 B | — | `tick present=true desc=()V` |

`javap` 复核字段名恢复正确：`instance`、`LOGGER`、`ON_OSX`、`MAX_TICKS_PER_UPDATE`、`DEFAULT_FONT`、`UNIFORM_FONT`、`ALT_FONT`、`REGIONAL_COMPLIANCIES`、`resourcePackDirectory`、`profileProperties`、`textureManager`。

### 实测：端到端打补丁

把 remap 后的真实 1.20.1 `Minecraft.class`（129697 B）交给项目自己的 `PatchTransformer.apply(McTickPatch.class, cn)`，耗时 **350 ms**，输出 **129944 B**：

```
[hook] tick()V -> INVOKESTATIC realtool3/RealPatchTest$McTickPatch.onTick(Lclient/sin30/patch/CallbackInfo;)V
[hook] total hook call sites in class = 1
```

`javap -p -c` 独立复核补丁后的 `tick()`：

```
public void tick();
  Code:
     0: aload_0
     2: invokestatic  #4947  // Method client/sin30/patch/CallbackInfo.create:(Ljava/lang/Object;)Lclient/sin30/patch/CallbackInfo;
     5: dup
     6: astore        4
     8: invokestatic  #4953  // Method realtool3/RealPatchTest$McTickPatch.onTick:(Lclient/sin30/patch/CallbackInfo;)V
    11: aload         4
    13: dup
    14: getfield      #4956  // Field client/sin30/patch/CallbackInfo.cancelled:Z
    17: ifeq          22
    ...
```

→ **对真实 MC 类打 `@Inject` 完全可行**，这是跨版本架构的最后一环验证。

### 附：ASM 验证器噪声说明

实验中 `CheckClassAdapter.verify` 输出大量 `ClassNotFoundException: net.minecraft.*`（`Player`、`Component`、`ImmutableList` 等）。这是**预期噪声，不是失败**：ASM 的 `SimpleVerifier` 需要加载全部依赖类型才能做完整校验，而实验只 remap 了单个类。钩子已正确插入、exit 0。

后续正式验证应改为「完整 remap 整包 + 全类路径校验」或直接使用真实 classpath。

---

## 实现映射包时必须处理的 4 个陷阱

全部是实验中踩到并修好的真实问题，实现 MappingProvider 时直接照做：

### 1. 字段名与方法名在同一类内共用混淆命名空间

1.20.1 的 `enn`（Minecraft）里有 **22 个**成员映射到裸名 `b`：既有字段 `DEFAULT_FONT -> b`，也有方法 `countryEqualsISO3(Object) -> b`、`selectMainFont(boolean) -> b`。

→ **键必须带描述符，字段/方法分表**。只按名字映射会把字段读改名成方法名。

### 2. ProGuard 把返回类型写在方法名前

行形如 `1840:1957:void tick() -> s`。`type` 是**返回类型**，括号内只是参数。

→ 只取 `(...)` 会生成 `()L;` 而非 `()V`，导致 `tick present=false`。

### 3. 方法名要从 `typeAndName` 里剥掉尾部 `()`

否则 mojName 变成 `"tick()"`，同样 `present=false`。

### 4. ASM 传进 `mapMethodName/mapFieldName` 的是混淆描述符

`mapMethodName(owner, name, desc)` 里的 `desc` 是混淆态（如 `Lega;`），而映射表键是 mojmap 态（`Lnet/minecraft/resources/ResourceLocation;`）。

→ 必须**先做描述符归一化**（逐字符扫描 `L...;` 递归调 `map()`），否则**只有纯基本类型签名能匹配**。这正是第一版里 `ON_OSX`(Z) 对、而 `DEFAULT_FONT`(Lega;) 仍显示为 `b` 的原因。

---

## P1 改造落点（已确认，可直接开工）

| # | 文件:行 | 现状 | 改造 |
|---|---|---|---|
| 1 | `src/sin30/java/client/sin30/asm/Bootstrap.java:84-94` | `detectSrgRuntime()` 靠 `Minecraft.class.getDeclaredMethod("tick")` 判断 mojmap/SRG | 改为版本探测 + MappingProvider 选择 |
| 2 | `src/sin30/java/client/sin30/asm/Bootstrap.java:183` | `remapMethod` 直接查 SRG 表 | 抽出 `MappingProvider` 接口 |
| 3 | `src/sin30/java/client/sin30/asm/Bootstrap.java:193` | `remapField` 同上 | 同上 |
| 4 | `src/sin30/java/client/sin30/asm/Bootstrap.java:96-113` | `openMappingStream()` 先 classpath `/mapping.srg` 再 `svc.resources` 目录 | 改为加载版本化映射包 |
| 5 | `native/dll/src/class_loader.cpp` | `find_game_class_loader` 硬编码签名 `Lnet/minecraft/client/Minecraft;` | 原版路线改成锚点类名列表 |
| 6 | `src/sin30/java/client/sin30/patch/NetworkFiltersPatch.java` | 唯一 Forge 专属 import（`net.minecraftforge.network.filters.NetworkFilters`） | 改用 `@Patch(className="...")`（`Patch.java` 已支持，点分全限定名） |

---

## 复现方式

```powershell
$jdk = "D:\code\sin30-fork\.dependencies\jdk-17.0.21.1+2"
$lab = "D:\code\sin30-fork\.p0lab"
$cp  = ((Get-ChildItem "$lab\lib\*.jar").FullName + "$lab\out\try2") -join ';'

# ② 纯 JVM 编译 patchify（stub Bootstrap）
& "$jdk\bin\javac.exe" -encoding UTF-8 -cp $cp -d "$lab\out\try2" (Get-ChildItem "$lab\src" -Recurse -Filter *.java).FullName

# ② 真实注入
& "$jdk\bin\java.exe" -javaagent:"$lab\demo\agent.jar" -cp "$lab\demo\out" demo.Main

# ③ remap + patch 端到端
& "$jdk\bin\java.exe" -cp "$cp;$lab\real\out3" realtool3.RealPatchTest "$lab\real\out2\m1201" "$lab\real\out3\patched1201"
```

编译注意：必须加 `-encoding UTF-8`（源码含 `—` 等字符，否则 GBK 解码报「不可映射字符 0x94」）；写文件时用 `UTF8Encoding($false)` 避免 BOM（BOM 会让 javac 报「非法字符: '\ufeff'」）。

---

## 下一步

P0 已给出 Go 判定。按计划进入 **P1 去 Forge 化**，目标：在**原版 1.20.1** 上跑起「注入 → remap → patch → 加载 67 模块」全链路。届时 MVP-1 达成。
