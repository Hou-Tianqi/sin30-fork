package asm.patchify.mapping;

/**
 * Runtime name-translation contract for {@link asm.patchify.loader.PatchTransformer}.
 *
 * <p>Patch handlers address Minecraft members by their <b>source</b> names — the
 * names the mod is compiled against (mojmap on 1.20.1+ ForgeGradle, or plain
 * mojmap on an unobfuscated runtime). The live game jar may use entirely
 * different names:
 *
 * <ul>
 *   <li>Forge 1.20.1 release jars: SRG ({@code m_91383_}, {@code f_91074_})</li>
 *   <li>Vanilla release jars: ProGuard obfuscation ({@code s}, {@code b})</li>
 *   <li>NeoForge 1.20.2+: mojmap at runtime, so names pass through</li>
 * </ul>
 *
 * <p>Rather than hard-coding one of these into the transformer, the framework
 * asks the host for a provider at startup. An absent provider means "names pass
 * through unchanged", which is the correct behaviour for a mojmap runtime and
 * lets the framework be exercised in a plain JVM with no Minecraft on the
 * classpath at all.
 *
 * @see MappingRegistry
 */
public interface MappingProvider {

    /**
     * Translate a method reference to its runtime name.
     *
     * @param ownerInternalName JVM internal name of the owner (slashes, no
     *                          {@code L} prefix or {@code ;} suffix)
     * @param sourceName        method name as written in the patch annotation
     * @param sourceDesc        method descriptor as written in the annotation
     * @return the runtime name, or {@code sourceName} when no translation is
     *         known
     */
    String remapMethod(String ownerInternalName, String sourceName, String sourceDesc);

    /**
     * Translate a field reference to its runtime name.
     *
     * <p>Fields deliberately carry no descriptor here: field descriptors are
     * far more brittle across versions than method descriptors, and every
     * caller in this codebase already disambiguates by owner. A provider that
     * must disambiguate overloaded-by-type fields should key on the owner
     * first.
     *
     * @param ownerInternalName JVM internal name of the owner
     * @param sourceName        field name as written in the patch annotation
     * @return the runtime name, or {@code sourceName} when no translation is
     *         known
     */
    String remapField(String ownerInternalName, String sourceName);

    /**
     * Translate a class internal name from its source spelling to the name the
     * live jar uses.
     *
     * <p>Needed because a vanilla release jar renames classes as well as
     * members: on 1.20.1 {@code net/minecraft/client/Minecraft} loads as
     * {@code enn}. A patch declares its target by source name, but the
     * transformer is handed the <b>runtime</b> name by the JVM, so the index has
     * to be translated once at registration time.
     *
     * <p>The default returns the input unchanged, which is correct for every
     * runtime that does not rename classes (Forge release jars, mojmap
     * runtimes) and lets implementations that only translate members stay
     * source-compatible.
     *
     * @param sourceInternalName JVM internal name as written in the patch
     * @return the runtime internal name, or {@code sourceInternalName} when
     *         unknown
     */
    default String remapClass(String sourceInternalName) {
        return sourceInternalName;
    }

    /**
     * Translate every class reference inside a JVM descriptor.
     *
     * <p>Patch handlers match live {@code MethodNode.desc} strings, and those
     * are written in runtime names. A handler declaring
     * {@code (Lnet/minecraft/world/level/BlockGetter;ZZF)V} can never match the
     * vanilla {@code (Lcls;ZZF)V} unless the descriptor is translated too, so
     * translating only the method name is not enough.
     *
     * <p>The default returns the input unchanged, for the same reason as
     * {@link #remapClass(String)}.
     *
     * @param sourceDesc descriptor as written in the patch annotation
     * @return the runtime descriptor, or {@code sourceDesc} when unknown
     */
    default String remapDescriptor(String sourceDesc) {
        return sourceDesc;
    }

    /**
     * @return {@code true} when the runtime jar uses names that differ from the
     *         compile-time source names. Callers use this to decide whether
     *         reflective lookups need the translated side of a name pair.
     */
    boolean isRemapping();
}
