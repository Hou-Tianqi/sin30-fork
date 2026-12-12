# P1 — 命名链实测：为什么必须做载荷级重写

## 背景

补丁框架修好之后（`MappingRegistry` 翻译注解里的 owner/name/desc），补丁能命中目标类了：
`reachable on vanilla = 29/30`（唯一缺失是 Forge 专属的 `NetworkFilters`）。

但补丁只是"往别人的字节码里插代码"。**载荷自己的 579 个类**仍按编译期的 mojmap 名字定义，
在纯原版运行时上直接链接失败。这两件事互相独立，缺一不可。

## 实测数据

探针：`.p0lab/leadcheck/src/client/sin30/asm/ChainCompare.java`
输入：`client-1.20.1.jar`（7436 个类）、`client_mappings-1.20.1.txt`（82388 条）、
`mapping.srg`（80654 条）、payload（579 个类）。

| 链路 | 载荷命名 | 运行时表 | 干净类 | 结论 |
|---|---|---|---:|---|
| B | mojmap | `client_mappings.txt` | **579/579** | 原版可用 |
| A | SRG（现状发布形态） | 无 | 393/579 | **186 个类必崩** |
| A′ | SRG | 组合表 `SRG→mojmap→ProGuard` | **579/579** | 原版可用，但需两张表 |
| B′ | mojmap | `mapping.srg` | 393/579 | 见下方注 |

> B′ 的 393 是**测量口径问题**，不是真实失败：Forge 的 `mapping.srg` 里 7436 条 `CL:` 全是
> 恒等映射，类名不参与重命名；探针把"live 类集合"从 srg 的成员表反推，漏掉了没有映射成员的类。
> Forge 路径实际不受影响。

## 关键结论

1. **发布形态是 SRG**。`reobfJar` 在 `jar` 之后跑，把 mojmap 成员名换成 SRG（`m_91383_`），
   类名保持 mojmap（`CL:` 恒等）。所以 dist 里的 jar 是「类名 mojmap + 成员名 SRG」。
2. **原版需要的是 ProGuard**（类名 `enn`、成员名 `s`），与 SRG 无交集。
3. 因此 P1 只需补一条路径：**运行时的类名资源不存在时，把载荷从 SRG 组合重写为 ProGuard**。
   Forge 路径（类名资源存在）完全不动，风险为零。
4. 组合表规模：methods=56998、fields=31000，构建一次约 1s，只在原版场景发生。

## 判定方法

不用类字面量探测（那本身就是对被探测类型的字节码引用，在原版上正是要避免的），
改用资源探测：

```java
gameLoader.getResource("net/minecraft/client/Minecraft.class") == null  →  原版/ProGuard
```

- 资源存在 → Forge（类名 mojmap）或 mojmap 运行时 → 载荷已匹配，不重写。
- 资源缺失 → 原版 → 重写。

## 已落地代码

- `src/sin30/java/client/sin30/asm/PayloadRemap.java`
  — 只依赖 `java.*` / ASM / Log4j，**不引用任何 Minecraft 类型**（否则就是它要解决的那个 bug）。
  — `forRuntime(ClassLoader)` 返回 `Remapper` 或 `null`。
