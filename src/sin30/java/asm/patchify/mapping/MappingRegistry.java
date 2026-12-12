package asm.patchify.mapping;

import java.util.Objects;

/**
 * Process-wide holder for the active {@link MappingProvider}.
 *
 * <p>Separated from {@link MappingProvider} so the interface stays a pure
 * contract with zero static state, while the framework keeps a single place to
 * look up the current provider.
 *
 * <p>The default is a pass-through provider: if the host never installs one,
 * patch annotations are treated as already holding runtime names. That is the
 * correct reading for a mojmap runtime (NeoForge 1.20.2+, unobfuscated
 * variants) and it is what lets the framework run under a bare JVM.
 */
public final class MappingRegistry {

    private static final MappingProvider IDENTITY = new MappingProvider() {
        @Override
        public String remapMethod(String ownerInternalName, String sourceName, String sourceDesc) {
            return sourceName;
        }

        @Override
        public String remapField(String ownerInternalName, String sourceName) {
            return sourceName;
        }

        @Override
        public boolean isRemapping() {
            return false;
        }
    };

    private static volatile MappingProvider active = IDENTITY;

    private MappingRegistry() {
    }

    /**
     * Installs the provider used by every subsequent patch transformation.
     *
     * <p>Passing {@code null} restores the pass-through provider, which is the
     * useful behaviour when a host tears down its mapping layer.
     *
     * @param provider the provider to install, or {@code null} to reset
     */
    public static void install(MappingProvider provider) {
        active = provider == null ? IDENTITY : provider;
    }

    /** @return the installed provider, never {@code null}. */
    public static MappingProvider get() {
        return active;
    }

    /** @return {@code true} when a non-identity provider is installed. */
    public static boolean isActive() {
        return active != IDENTITY;
    }

    /**
     * Translate a method reference through the installed provider.
     *
     * <p>Convenience shim so the transformer reads as a single call per site.
     */
    public static String remapMethod(String ownerInternalName, String sourceName, String sourceDesc) {
        MappingProvider p = active;
        String out = p.remapMethod(ownerInternalName, sourceName, sourceDesc);
        return out == null ? sourceName : out;
    }

    /** Translate a field reference through the installed provider. */
    public static String remapField(String ownerInternalName, String sourceName) {
        MappingProvider p = active;
        String out = p.remapField(ownerInternalName, sourceName);
        return out == null ? sourceName : out;
    }

    /**
     * Translate a class internal name through the installed provider.
     *
     * <p>Used by the patch index: patches are registered by the name in their
     * {@code @Patch} annotation, which is a source name, while the transformer
     * is handed runtime names.
     */
    public static String remapClass(String sourceInternalName) {
        MappingProvider p = active;
        String out = p.remapClass(sourceInternalName);
        return out == null ? sourceInternalName : out;
    }

    /** Translate every class reference inside a descriptor through the provider. */
    public static String remapDescriptor(String sourceDesc) {
        MappingProvider p = active;
        String out = p.remapDescriptor(sourceDesc);
        return out == null ? sourceDesc : out;
    }

    /** @return {@code true} when the installed provider reports active remapping. */
    public static boolean isRemapping() {
        return active.isRemapping();
    }

    /** Rejects providers that cannot identify themselves; kept for defensive use. */
    static void requireNonNull(MappingProvider provider, String what) {
        Objects.requireNonNull(provider, what);
    }
}
