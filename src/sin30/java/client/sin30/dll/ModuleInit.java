package client.sin30.dll;

import asm.patchify.loader.ClassAgent;
import client.sin30.asm.PayloadRemap;
import java.io.InputStream;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Method;
import java.lang.reflect.InvocationTargetException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.commons.ClassRemapper;
import org.objectweb.asm.commons.Remapper;

/**
 * One-shot bootstrap that is loaded by a throwaway {@code URLClassLoader}
 * (parent = Forge GameClassLoader) and re-defines every class in sin30°.jar onto
 * the GameClassLoader itself.
 *
 * <p>This is necessary because retransformed Minecraft classes contain
 * {@code INVOKESTATIC} references to our patch handlers (e.g.
 * {@code INVOKESTATIC client/sin30/patch/ConnectionPatch.transformReceive}).
 * When the JVM resolves those references it uses the Minecraft class's
 * defining loader (cpw.mods.cl.ModuleClassLoader). If our classes only live
 * in a sibling URLClassLoader, resolution fails with
 * {@code NoClassDefFoundError} / {@code VerifyError}.</p>
 *
 * <p>Steps:</p>
 * <ol>
 *   <li>Use the live {@link Instrumentation} (already populated by
 *       {@code instrument.dll}'s {@code Agent_OnAttach}) to {@code redefineModule}
 *       java.base/java.lang open to this module, so reflective access to
 *       {@code ClassLoader.defineClass} works without JVM args.</li>
 *   <li>Walk the jar. {@code .class} entries get re-defined on the game
 *       loader; everything else is extracted to a temp directory and exposed
 *       via the {@code svc.resources} system property so
 *       {@code Bootstrap} and {@code Sin30Client} can still find their
 *       resources (mapping.srg, cloud assets, webui static files).</li>
 *   <li>Hand off to {@link ClientInit#start(String)} loaded through the
 *       game loader.</li>
 * </ol>
 */
public final class ModuleInit {
    private static final Logger LOGGER = LogManager.getLogger("ModuleInit");
    public static final String RESOURCES_PROP = "svc.resources";

    private ModuleInit() {
    }

    public static void load(String jarPath, ClassLoader gameLoader) throws Throwable {
        trace("ModuleInit.load entered jar=" + jarPath + " loader=" + gameLoader);
        LOGGER.info("ModuleInit.load jar={} gameLoader={}", jarPath, gameLoader);
        long t0 = System.nanoTime();

        // The DLL invokes this method from a freshly attached native thread.
        // Its context loader is the application loader (or null), while Forge's
        // SLF4J provider is visible through the game loader. ServiceLoader then
        // compares the provider against a different SLF4JServiceProvider
        // interface and reports "not a subtype".
        Thread bootstrapThread = Thread.currentThread();
        ClassLoader previousContextLoader = bootstrapThread.getContextClassLoader();
        bootstrapThread.setContextClassLoader(gameLoader);
        trace("context class loader set to gameLoader=" + gameLoader
                + " previous=" + previousContextLoader);

        Instrumentation inst = ClassAgent.getInstrumentation();
        if (inst == null) {
            throw new IllegalStateException("ClassAgent.getInstrumentation() returned null - "
                    + "did instrument.dll Agent_OnAttach run?");
        }

        openJavaBaseToSelf(inst);

        Method defineClass = ClassLoader.class.getDeclaredMethod(
                "defineClass", String.class, byte[].class, int.class, int.class);
        defineClass.setAccessible(true);
        Method findLoadedClass = ClassLoader.class.getDeclaredMethod(
                "findLoadedClass", String.class);
        findLoadedClass.setAccessible(true);

        Path resourceDir = Paths.get(System.getProperty("java.io.tmpdir"),
                "svc-resources-" + ProcessHandle.current().pid());
        Files.createDirectories(resourceDir);

        // Pass 1: read every entry. Defer .class defines until pass 2 so we can
        // retry in dependency order (a patch class extending a sin30 base class
        // can only be defined after its super has been defined).
        LinkedHashMap<String, byte[]> pendingClasses = new LinkedHashMap<>();
        int resourceCount = 0;

        try (ZipFile zip = new ZipFile(jarPath)) {
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                if (entry.isDirectory()) continue;
                String name = entry.getName();
                if (name.startsWith("META-INF/")) continue;

                byte[] bytes;
                try (InputStream is = zip.getInputStream(entry)) {
                    bytes = is.readAllBytes();
                }

                if (name.endsWith(".class")) {
                    String className = name.substring(0, name.length() - 6).replace('/', '.');
                    // ModuleInit itself is already live in this URLClassLoader.
                    if (className.equals(ModuleInit.class.getName())) continue;
                    // Patch/agent classes can already be defined by Forge or the
                    // attach agent. A second definition on the same loader fails
                    // with LinkageError and aborts the whole bootstrap.
                    if (isDefinedOnLoader(findLoadedClass, gameLoader, className)) continue;
                    pendingClasses.put(className, bytes);
                } else {
                    Path target = resourceDir.resolve(name);
                    Path parent = target.getParent();
                    if (parent != null) Files.createDirectories(parent);
                    Files.write(target, bytes);
                    resourceCount++;
                }
            }
        }

        int rewritten = remapPendingClasses(gameLoader, pendingClasses);

        int classCount = definePassUntilFixedPoint(defineClass, findLoadedClass, gameLoader, pendingClasses);

        if (!pendingClasses.isEmpty()) {
            LOGGER.warn("{} class(es) could not be defined on gameLoader after fixed-point retry:",
                    pendingClasses.size());
            for (Map.Entry<String, byte[]> e : pendingClasses.entrySet()) {
                try {
                    if (isDefinedOnLoader(findLoadedClass, gameLoader, e.getKey())) continue;
                    defineClass.invoke(gameLoader, e.getKey(), e.getValue(), 0, e.getValue().length);
                } catch (Throwable t) {
                    Throwable cause = t.getCause() != null ? t.getCause() : t;
                    LOGGER.warn("  {} -> {}", e.getKey(), cause.toString());
                }
            }
            throw new IllegalStateException("Payload classes could not be defined: " + pendingClasses.keySet());
        }

        System.setProperty(RESOURCES_PROP, resourceDir.toAbsolutePath().toString());

        long ms = (System.nanoTime() - t0) / 1_000_000L;
        LOGGER.info("Defined {} classes ({} rewritten), extracted {} resources to {} ({} ms)",
                classCount, rewritten, resourceCount, resourceDir, ms);

        try {
            trace("before ClientInit Class.forName");
            final Class<?> bootstrapCls;
            try {
                bootstrapCls = Class.forName("client.sin30.dll.ClientInit", true, gameLoader);
                trace("ClientInit Class.forName returned loader=" + bootstrapCls.getClassLoader());
            } catch (Throwable t) {
                trace("ClientInit Class.forName failed", t);
                throw t;
            }
            LOGGER.info("ClientInit loader (should be gameLoader): {}", bootstrapCls.getClassLoader());
            final Method start;
            try {
                start = bootstrapCls.getMethod("start", String.class);
                trace("ClientInit.start method resolved");
                // The bridge is loaded by a temporary URLClassLoader while the
                // entry class is defined by Forge's TransformingClassLoader.
                // Explicitly open the resolved public method so the hand-off does
                // not depend on the caller module selected by reflection.
                start.setAccessible(true);
                trace("ClientInit.start method made accessible");
            } catch (Throwable t) {
                trace("ClientInit.start method lookup failed", t);
                throw t;
            }
            try {
                trace("before ClientInit.start invoke");
                start.invoke(null, jarPath);
                trace("ClientInit.start invoke returned");
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                trace("ClientInit.start invoke target failed", cause);
                throw cause;
            } catch (Throwable t) {
                trace("ClientInit.start invoke failed", t);
                throw t;
            }
        } finally {
            // The native bootstrap thread exits after this call. Restore its
            // original context in case the bridge is reused by a later attach.
            bootstrapThread.setContextClassLoader(previousContextLoader);
        }
    }

    private static void trace(String message) {
        trace(message, null);
    }

    private static void trace(String message, Throwable failure) {
        StringBuilder out = new StringBuilder(message).append('\n');
        if (failure != null) {
            StringWriter sw = new StringWriter();
            failure.printStackTrace(new PrintWriter(sw));
            out.append(sw);
        }
        String line = out.toString();
        try {
            Path file = Paths.get(System.getProperty("java.io.tmpdir"), "sin30-bootstrap-java.log");
            Files.writeString(file, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Throwable ignored) {
        }
        try {
            System.err.print("[sin30-bootstrap] " + line);
        } catch (Throwable ignored) {
        }
    }

    /**
     * Rewrites every pending class from the names it was built with to the names
     * the live jar actually uses.
     *
     * <p>The payload is packaged as SRG (class names mojmap, members
     * {@code m_91383_}) because {@code reobfJar} runs before packaging. A Forge
     * runtime uses the same SRG, so nothing changes there. A vanilla runtime uses
     * ProGuard names, where 186 of 579 payload classes would otherwise name a
     * type that does not exist and throw {@code NoClassDefFoundError} as soon as
     * any referencing method ran.
     *
     * <p>This must happen here rather than at build time: one artifact has to
     * serve both runtimes, and the decision depends on the live jar.
     *
     * @return how many classes were rewritten, for the bootstrap log
     */
    private static int remapPendingClasses(ClassLoader gameLoader,
                                           LinkedHashMap<String, byte[]> pending) {
        try {
            Remapper remapper = PayloadRemap.forRuntime(gameLoader);
            if (remapper == null) {
                LOGGER.info("Payload naming already matches the live jar; nothing to rewrite");
                return 0;
            }
            int rewritten = 0;
            Map<String, byte[]> out = new LinkedHashMap<>(pending.size());
            for (Map.Entry<String, byte[]> entry : pending.entrySet()) {
                try {
                    ClassReader reader = new ClassReader(entry.getValue());
                    ClassWriter writer = new ClassWriter(0);
                    reader.accept(new ClassRemapper(writer, remapper), 0);
                    byte[] bytes = writer.toByteArray();
                    // The class's own name is rewritten too, so the key handed to
                    // defineClass has to follow: defineClass rejects a name that
                    // disagrees with the bytes, and the fixed-point pass keys on
                    // it when checking findLoadedClass.
                    String newName = remapper.map(entry.getKey().replace('.', '/'));
                    String dotted = newName == null
                            ? entry.getKey()
                            : newName.replace('/', '.');
                    out.put(dotted, bytes);
                    if (!java.util.Arrays.equals(bytes, entry.getValue())) rewritten++;
                } catch (Throwable t) {
                    // A class that cannot be rewritten is kept verbatim: it may
                    // reference nothing outside the payload, in which case it still
                    // works, and dropping it would guarantee failure.
                    LOGGER.warn("Could not rewrite {}: {}", entry.getKey(), t.toString());
                    out.put(entry.getKey(), entry.getValue());
                }
            }
            pending.clear();
            pending.putAll(out);
            LOGGER.info("Rewrote {} of {} payload classes for the live jar", rewritten, out.size());
            return rewritten;
        } catch (Throwable t) {
            // Never abort the bootstrap here: an unrewritten payload yields a clear
            // linkage error, while throwing would hide it behind a bootstrap failure.
            LOGGER.error("Payload rewrite failed; continuing with build-time names", t);
            return 0;
        }
    }

    /**
     * Defines classes onto {@code gameLoader} in repeated passes. Each pass
     * retries everything that previously failed; this terminates either when
     * all entries are defined or when a full pass made no progress (genuinely
     * missing dependency). The remaining failures stay in {@code pending} for
     * the caller to log.
     */
    private static int definePassUntilFixedPoint(Method defineClass,
                                                  Method findLoadedClass,
                                                  ClassLoader gameLoader,
                                                  LinkedHashMap<String, byte[]> pending) {
        int total = 0;
        boolean progressed = true;
        while (progressed && !pending.isEmpty()) {
            progressed = false;
            Iterator<Map.Entry<String, byte[]>> it = pending.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, byte[]> entry = it.next();
                try {
                    if (isDefinedOnLoader(findLoadedClass, gameLoader, entry.getKey())) {
                        it.remove();
                        progressed = true;
                        continue;
                    }
                    defineClass.invoke(gameLoader, entry.getKey(),
                            entry.getValue(), 0, entry.getValue().length);
                    it.remove();
                    progressed = true;
                    total++;
                } catch (Throwable t) {
                    try {
                        if (isDefinedOnLoader(findLoadedClass, gameLoader, entry.getKey())) {
                            it.remove();
                            progressed = true;
                        }
                    } catch (Throwable ignored) {
                        // Keep the entry for the next dependency pass.
                    }
                    // Leave it in the pending map; another pass might succeed
                    // once dependencies are defined. The non-recoverable
                    // failures are logged by the caller.
                }
            }
        }
        return total;
    }

    private static boolean isDefinedOnLoader(Method findLoadedClass,
                                              ClassLoader gameLoader,
                                              String className) {
        try {
            // Do not call Class.forName as a fallback here: the smoke host and
            // Forge both expose the development classpath through gameLoader,
            // and that call would eagerly load the unprocessed class before the
            // transformed payload gets a chance to define it.
            return findLoadedClass.invoke(gameLoader, className) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void openJavaBaseToSelf(Instrumentation inst) {
        Module javaBase = ClassLoader.class.getModule();
        Module here = ModuleInit.class.getModule();
        try {
            inst.redefineModule(
                    javaBase,
                    Set.of(),
                    Map.of(),
                    Map.of("java.lang", Set.of(here)),
                    Set.of(),
                    Map.of());
        } catch (Throwable t) {
            LOGGER.warn("redefineModule for java.base/java.lang failed (may be already open): {}",
                    t.toString());
        }
    }
}
