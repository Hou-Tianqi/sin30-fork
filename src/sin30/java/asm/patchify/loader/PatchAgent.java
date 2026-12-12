package asm.patchify.loader;

import java.lang.instrument.Instrumentation;
import java.util.ArrayList;
import java.util.List;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Java agent entry point — loaded by the system class loader when the JVM is started with
 * {@code -javaagent:<this jar>}.
 *
 * <p>In a ForgeGradle dev environment the mod jar and the agent jar are the same file but get
 * loaded by different class loaders (system vs the Forge module layer). That means the static
 * fields on this class are NOT shared between agent-side and mod-side copies of
 * {@code PatchAgent}. To bridge the gap we stash {@link Instrumentation} in
 * {@link System#getProperties()} under {@link #INSTRUMENTATION_KEY} so the mod can retrieve it
 * regardless of which class loader it lives in.</p>
 */
public final class PatchAgent {
    public static final String INSTRUMENTATION_KEY = "oz.instrumentation";
    private static final Logger LOGGER = LogManager.getLogger(PatchAgent.class);

    private static volatile boolean transformerInstalled = false;

    private PatchAgent() {
    }

    public static void premain(String args, Instrumentation inst) {
        install(inst);
    }

    public static void agentmain(String args, Instrumentation inst) {
        install(inst);
    }

    public static synchronized void install(Instrumentation inst) {
        Object existing = System.getProperties().get(INSTRUMENTATION_KEY);
        if (existing == inst) {
            return;
        }
        System.getProperties().put(INSTRUMENTATION_KEY, inst);
        // Also store under ClassAgent's key so ClassAgent.getInstrumentation()
        // works in all code paths (DLL injection, runClient0, etc.).
        System.getProperties().put(ClassAgent.INSTRUMENTATION_KEY, inst);
        LOGGER.info("agent attached, retransform supported = {}", inst.isRetransformClassesSupported());
    }

    /**
     * Looks up the {@link Instrumentation} stashed by {@link #premain}. Works across class loaders.
     */
    public static Instrumentation getInstrumentation() {
        Object instObj = System.getProperties().get(INSTRUMENTATION_KEY);
        return instObj instanceof Instrumentation ? (Instrumentation) instObj : null;
    }

    /**
     * Install a transformer for the currently registered patches and retransform any patch target
     * that is already loaded. Called from mod code once {@link PatchRegistry} is populated.
     */
    public static synchronized void installPatchesAndRetransform() {
        if (transformerInstalled) {
            LOGGER.info("Patches already installed; skipping duplicate retransform request");
            return;
        }
        Instrumentation inst = getInstrumentation();
        if (inst == null) {
            LOGGER.warn("agent not attached; cannot install patches");
            return;
        }
        PatchClassFileTransformer transformer = new PatchClassFileTransformer();
        inst.addTransformer(transformer, true);
        transformerInstalled = true;
        List<Class<?>> retransform = new ArrayList<>();
        for (Class<?> patch : PatchRegistry.getPatches()) {
            asm.patchify.annotation.Patch ann = patch.getAnnotation(asm.patchify.annotation.Patch.class);
            if (ann == null) continue;
            // Resolved from the class file: evaluating value() would load the target,
            // which a vanilla runtime only has under its obfuscated name.
            String targetInternal = PatchTargets.internalName(patch);
            if (targetInternal == null) continue;
            String targetDotted = targetInternal.replace('/', '.');
            if (!ann.className().isEmpty()) {
                // className-based patches target optional mod classes.
                // Check if the class is already loaded via Instrumentation.
                for (Class<?> loaded : inst.getAllLoadedClasses()) {
                    if (loaded.getName().equals(targetDotted)) {
                        LOGGER.debug("Found already-loaded target {} for className-based patch {}",
                                targetDotted, patch.getName());
                        if (inst.isModifiableClass(loaded)) {
                            retransform.add(loaded);
                        } else {
                            LOGGER.warn("Cannot retransform unmodifiable target {}", targetDotted);
                        }
                        break;
                    }
                }
                continue;
            }
            // A value()-based patch can only be retransformed when the target class is
            // actually loaded. On a runtime that renamed it (vanilla), the name in the
            // annotation matches nothing here; the transformer still catches the class at
            // load time under its obfuscated name via the mapping provider.
            Class<?> target = null;
            for (Class<?> loaded : inst.getAllLoadedClasses()) {
                if (loaded.getName().equals(targetDotted)) {
                    target = loaded;
                    break;
                }
            }
            if (target == null) {
                LOGGER.debug("Patch target {} is not loaded yet — transformer will catch it", targetDotted);
                continue;
            }
            if (inst.isModifiableClass(target)) {
                retransform.add(target);
            } else {
                LOGGER.warn("Cannot retransform unmodifiable target {}", targetDotted);
            }
        }
        if (retransform.isEmpty()) {
            return;
        }
        // Retransform one class at a time so we can pinpoint which patch produces invalid
        // bytecode if the JVM throws VerifyError / LinkageError.
        int success = 0;
        for (Class<?> target : retransform) {
            try {
                inst.retransformClasses(target);
                success++;
            } catch (Throwable t) {
                LOGGER.error("Retransform failed for {}: {}", target.getName(), t.toString());
            }
        }
        LOGGER.info("Retransformed {} / {} patch target(s)", success, retransform.size());
    }
}
