# P1 blocker: class names are obfuscated too

Measured on the real vanilla jar (`.p0lab/mc/client-1.20.1.jar`, 7,436 classes).

## The gap

The P1 work made *member* names translatable (SRG / ProGuard / identity), but a
vanilla release jar also renames **classes**:

| source (mojmap) | vanilla runtime |
|---|---|
| `net/minecraft/client/Minecraft` | `enn` |
| `net/minecraft/client/gui/Gui` | `eow` |
| `net/minecraft/client/renderer/GameRenderer` | `fjq` |
| `net/minecraft/client/player/LocalPlayer` | `fiy` |
| `net/minecraft/client/multiplayer/ClientPacketListener` | `fex` |
| `net/minecraft/world/level/BlockGetter` | `cls` |
| `net/minecraft/world/entity/Entity` | `bfj` |
| `net/minecraft/core/BlockPos` | `gu` |

Forge release jars do **not** do this: every `CL:` line in `mapping.srg` is
identity (7,436 identity, 0 renamed), which is why the gap never showed up
before P1.

## Consequence 1 — no patch can fire

`PatchClassFileTransformer.rebuildIndex()` keys `patchesByTarget` by the internal
name derived from the `@Patch` annotation, i.e. a source name. The transformer
then looks up the JVM-supplied `className`. On a vanilla jar those two are in
different namespaces.

Measured with the 31 registered patches (30 distinct targets):

| jar | targets reachable |
|---|---|
| `client-1.20.1.jar` (vanilla) | **2 / 30** |
| `mc-1.20.1-mojmap.jar` (mojmap) | 29 / 30 |

The two that survive are `com/mojang/blaze3d/platform/GLX` and
`com/mojang/blaze3d/platform/GlStateManager` — Mojang's own libraries, not
renamed by ProGuard. So the vanilla chain is effectively 0% patched.

## Consequence 2 — descriptors never match

62 annotation `desc`/`at` sites spell types with source names, e.g.

```
desc = "(Lnet/minecraft/world/level/BlockGetter;Lnet/minecraft/world/entity/Entity;ZZF)V"
```

The live `MethodNode.desc` on a vanilla jar is `(Lcls;Lbfj;ZZF)V`. Remapping
only the method *name* leaves the descriptor unmatched, so the handler is
dropped even when the class is reached.

## What is missing

1. `MappingData` has no class table (`methods` / `fields` only) — add a
   source→runtime class map, parsed from ProGuard class lines and from SRG
   `CL:` lines.
2. `MappingProvider` / `MappingRegistry` expose no `remapClass` and no
   `remapDescriptor` — add both (descriptor remap needs the class map, because
   `L...;` entries inside a descriptor are class references).
3. `PatchClassFileTransformer.rebuildIndex()` must key by the **runtime** name.
4. `PatchTransformer` must remap descriptors before comparing them.

## Fix (landed)

1. `MappingData` gained a `classes` table, filled from ProGuard class lines and
   SRG `CL:` lines (identity entries dropped, so `remapsClasses()` stays false
   on a Forge jar rather than reporting 7,436 no-op entries).
2. `MappingData#remapClass` / `#remapDescriptor` translate a name and every
   `L...;` reference inside a descriptor.
3. `MappingProvider` / `MappingRegistry` expose `remapClass` / `remapDescriptor`
   as `default` methods that pass through, so a members-only provider still
   compiles and a mojmap runtime pays nothing.
4. `PatchClassFileTransformer.rebuildIndex()` keys by the runtime name.
5. `PatchTransformer` remaps the descriptor in `collectHandler` (after the
   method lookup, which is keyed by the source descriptor) and in all five
   bytecode-comparison sites: `injectAroundInvoke`, `wrapInvoke`, the
   `@ModifyLocals` anchor, and both method-bounded slice boundaries.

## Verification

Reachability of the 31 real patches (30 distinct targets) on
`client-1.20.1.jar`, index built the way the transformer builds it:

| state | reachable |
|---|---|
| before | 2 / 30 |
| after | **29 / 30** |

The one miss is `net/minecraftforge/network/filters/NetworkFilters` — a Forge
class that correctly does not exist on a vanilla runtime.

Descriptor matching against real bytecode, four representative patch pairs:

```
BlockGetter.getBlockEntity (Lnet/minecraft/core/BlockPos;)L...BlockEntity;
  -> cls.c_(Lgu;)Lczn;            match=YES
Entity.setPos (DDD)V
  -> bfj.e(DDD)V                  match=YES
Minecraft.tick ()V
  -> enn.s()V                     match=YES
Gui.render (Lnet/minecraft/client/gui/GuiGraphics;F)V
  -> eow.a(Leox;F)V               match=YES
```

4/4. Name-only remapping would have matched at most the `()V` case, since the
other three carry class references inside the descriptor.
