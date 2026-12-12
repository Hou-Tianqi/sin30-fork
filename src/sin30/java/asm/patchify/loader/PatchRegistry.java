package asm.patchify.loader;

import asm.patchify.annotation.Patch;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Runtime registry for {@link Patch}-annotated classes.
 *
 * <p>The original obfuscated client relied on a custom class-load transformer to wire up
 * {@code @Inject} / {@code @Overwrite} / {@code @WrapInvoke} handlers. The transformer is
 * provided by the loader and is not part of this restored source; this registry exposes the
 * patch list so a coremod / launch plugin can drive the transformation, and provides a
 * lightweight no-op fallback when no transformer is installed.</p>
 */
public final class PatchRegistry {
    private static final Logger LOGGER = LogManager.getLogger(PatchRegistry.class);
    private static final List<Class<?>> PATCHES = new ArrayList<>();

    private PatchRegistry() {
    }

    public static void register(Class<?> patchClass) {
        Patch annotation = patchClass.getAnnotation(Patch.class);
        if (annotation == null) {
            throw new IllegalArgumentException(patchClass.getName() + " is missing @Patch");
        }
        synchronized (PATCHES) {
            if (!PATCHES.contains(patchClass)) {
                PATCHES.add(patchClass);
                LOGGER.debug("Registered patch {} -> {}", patchClass.getName(), targetName(annotation));
            }
        }
    }

    /**
     * Resolves the annotation's target name without evaluating {@link Patch#value()}.
     *
     * <p>Reading {@code value()} makes the JVM resolve the class literal stored in the
     * annotation, and on a runtime that does not ship that class — a vanilla jar for
     * every Minecraft target, or any runtime for an optional-mod target — resolution
     * throws {@link java.lang.reflect.TypeNotPresentException}. Since this runs while
     * the patch list is being built, one unresolvable patch would abort registration of
     * all of them. {@link Patch#className()} is a plain string and always readable.
     */
    static String targetName(Patch annotation) {
        String explicit = annotation.className();
        if (!explicit.isEmpty()) {
            return explicit;
        }
        try {
            return annotation.value().getName();
        } catch (Throwable t) {
            // The value is only needed for a log line; the transformer resolves the
            // target again itself and reports its own failures.
            return "<unresolved>";
        }
    }
    public static List<Class<?>> getPatches() {
        synchronized (PATCHES) {
            return Collections.unmodifiableList(new ArrayList<>(PATCHES));
        }
    }
}
