package asm.patchify.loader;

import asm.patchify.annotation.Patch;
import java.io.InputStream;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.objectweb.asm.AnnotationVisitor;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Resolves which class a {@link Patch} targets, without resolving that class.
 *
 * <h2>Why not just call {@code annotation.value()}</h2>
 *
 * <p>{@code @Patch(Minecraft.class)} stores a class literal in the annotation, and reading
 * it through reflection makes the JVM load that class. On a runtime that does not ship it
 * the read throws {@link java.lang.reflect.TypeNotPresentException} — which is every
 * Minecraft target on a vanilla jar (the class is there but under a ProGuard name), and
 * every optional-mod target everywhere. Because patches are registered in a loop, one such
 * throw aborts the whole list, so the framework would lose all 30 patches rather than the
 * few that genuinely cannot apply.
 *
 * <p>The class literal is, in the class file, just a UTF-8 constant holding a descriptor
 * such as {@code Lnet/minecraft/client/Minecraft;}. Reading it through ASM's annotation
 * visitor yields a {@link Type} built from that string and never triggers loading. That is
 * the same mechanism {@link MappingRegistry} relies on elsewhere: the payload knows names,
 * not classes.
 */
public final class PatchTargets {
    private static final Logger LOGGER = LogManager.getLogger(PatchTargets.class);

    private PatchTargets() {
    }

    /**
     * @param patchClass a class carrying {@link Patch}
     * @return the target's internal name ({@code net/minecraft/client/Minecraft}), or
     *         {@code null} when the annotation names no target at all
     */
    public static String internalName(Class<?> patchClass) {
        Patch annotation = patchClass.getAnnotation(Patch.class);
        if (annotation == null) {
            return null;
        }
        String explicit = annotation.className();
        if (!explicit.isEmpty()) {
            return explicit.replace('.', '/');
        }
        String fromConstantPool = readValueDescriptor(patchClass);
        if (fromConstantPool != null) {
            return fromConstantPool;
        }
        // Only reached when the class file could not be read back (a generator that does
        // not emit the annotation bytes). Reflection is still worth one try, guarded so a
        // missing type degrades to "no target" instead of killing the registration loop.
        try {
            Class<?> value = annotation.value();
            return value == void.class ? null : Type.getInternalName(value);
        } catch (Throwable t) {
            LOGGER.warn("Patch {} names a target that is absent from this runtime ({})",
                    patchClass.getName(), t.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * Reads {@code Patch.value} straight out of the class file's annotation attribute.
     *
     * @return the target's internal name, or {@code null} if the annotation is absent or
     *         carries no {@code value}
     */
    private static String readValueDescriptor(Class<?> patchClass) {
        String resource = patchClass.getName().replace('.', '/') + ".class";
        ClassLoader loader = patchClass.getClassLoader();
        try (InputStream is = loader == null
                ? ClassLoader.getSystemResourceAsStream(resource)
                : loader.getResourceAsStream(resource)) {
            if (is == null) {
                return null;
            }
            String[] found = new String[1];
            new ClassReader(is).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
                    if (!Type.getDescriptor(Patch.class).equals(descriptor)) {
                        return null;
                    }
                    return new AnnotationVisitor(Opcodes.ASM9) {
                        @Override
                        public void visit(String name, Object value) {
                            if ("value".equals(name) && value instanceof Type type) {
                                String internal = type.getInternalName();
                                // `void.class` is the declared default, meaning "no target".
                                if (!"java/lang/Void".equals(internal) && !"void".equals(internal)) {
                                    found[0] = internal;
                                }
                            }
                        }
                    };
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return found[0];
        } catch (Throwable t) {
            LOGGER.debug("Could not read @Patch off {}: {}", resource, t.toString());
            return null;
        }
    }
}
