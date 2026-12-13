package client.sin30.asm;

import java.io.InputStream;
import net.minecraft.client.Minecraft;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import asm.patchify.mapping.MappingProvider;
import asm.patchify.mapping.MappingRegistry;
import client.sin30.Sin30Client;

/**
 * Initialises the runtime name mapping used by {@link
 * asm.patchify.loader.PatchTransformer} when patch handlers refer to Minecraft
 * members by their source name in annotation strings.
 *
 * <p>Why this exists:
 * <ul>
 *   <li>The mod is compiled against readable names (e.g. {@code tick}), but a
 *       shipping game jar carries different names. Forge release jars use SRG
 *       ({@code m_91383_}); a <b>vanilla</b> jar uses ProGuard names
 *       ({@code s}). Bytecode invocations are rewritten at build time, but
 *       string literals in annotations are not, so they need translating at
 *       runtime.</li>
 *   <li>Which names are live is decided by probing, not by build flags: a
 *       class or method is present under its readable name only on a mojmap
 *       runtime (dev workspace, NeoForge 1.20.2+, unobfuscated variants).</li>
 *   <li>The mapping table is therefore loaded from whichever file the
 *       installation provides: {@code mapping.srg} (Forge) or
 *       {@code client_mappings.txt} (Mojang's ProGuard export, which ships with
 *       every version json and is what a vanilla runtime needs).</li>
 * </ul>
 */
public final class Bootstrap {
    private static final Logger LOGGER = LogManager.getLogger("Bootstrap");

    /**
     * Mapping source names to runtime names; see {@link MappingData} for the
     * key format and the reason fields and methods live in separate tables.
     */
    private static MappingData data = new MappingData();

    private static volatile boolean initialized = false;
    private static volatile boolean runtimeIsObfuscated = false;
    private static volatile boolean runtimeIsIntermediary = false;

    /**
     * Probe class for a Fabric runtime.
     *
     * <p>{@code class_310} is {@code Minecraft} in intermediary naming, and the
     * number is stable across 1.20.1 through 1.21.11 — the intermediary namespace
     * is explicitly designed to keep one class name forever, which is what lets a
     * single payload target a whole version range. A string lookup is used
     * because the class has no readable name to reference at compile time.
     */
    private static final String INTERMEDIARY_PROBE = "net.minecraft.class_310";

    /**
     * Adapter exposing the static helpers through the framework-level {@link
     * MappingProvider} contract, so the transformer can remap without linking
     * back to this class.
     */
    private static final MappingProvider PROVIDER = new MappingProvider() {
        @Override
        public String remapMethod(String ownerInternalName, String sourceName, String sourceDesc) {
            return Bootstrap.remapMethod(ownerInternalName, sourceName, sourceDesc);
        }

        @Override
        public String remapField(String ownerInternalName, String sourceName) {
            return Bootstrap.remapField(ownerInternalName, sourceName);
        }

        @Override
        public String remapClass(String sourceInternalName) {
            return Bootstrap.remapClass(sourceInternalName);
        }

        @Override
        public String remapDescriptor(String sourceDesc) {
            return Bootstrap.remapDescriptor(sourceDesc);
        }

        @Override
        public boolean isRemapping() {
            return runtimeIsObfuscated;
        }
    };

    private Bootstrap() {
    }

    public static synchronized void init() {
        if (initialized) return;
        initialized = true;
        long t0 = System.nanoTime();
        runtimeIsIntermediary = detectIntermediaryRuntime();
        runtimeIsObfuscated = runtimeIsIntermediary || detectObfuscatedRuntime();
        if (runtimeIsObfuscated) {
            loadMappings();
        }
        Sin30Client.isMCPMapped = runtimeIsObfuscated;
        MappingRegistry.install(PROVIDER);
        long ms = (System.nanoTime() - t0) / 1_000_000L;
        LOGGER.info("Runtime names = {} (methods={}, fields={}, loaded in {} ms)",
                runtimeIsIntermediary ? "intermediary"
                        : runtimeIsObfuscated ? "obfuscated" : "readable",
                data.methods.size(), data.fields.size(), ms);
    }

    /**
     * @return {@code true} when the live game names classes in Fabric's
     *         intermediary namespace.
     *
     * <p>This must be tested before {@link #detectObfuscatedRuntime()}: a
     * Fabric runtime also renames members, so the tick probe alone reports it as
     * merely "obfuscated" and the loader then picks a ProGuard table, which
     * describes names that Fabric does not use. The loader does not rewrite the
     * jar on disk either — it renames lookups inside its own class loader — so the
     * only reliable signal is whether an intermediary class name resolves.
     */
    private static boolean detectIntermediaryRuntime() {
        for (ClassLoader loader : new ClassLoader[]{
                Bootstrap.class.getClassLoader(), ClassLoader.getSystemClassLoader()}) {
            if (loader == null) continue;
            try {
                Class.forName(INTERMEDIARY_PROBE, false, loader);
                return true;
            } catch (ClassNotFoundException | LinkageError ignored) {
                // Not this loader; try the next.
            } catch (Throwable t) {
                LOGGER.warn("Could not probe {} for naming detection: {}", INTERMEDIARY_PROBE, t.toString());
            }
        }
        return false;
    }

    /**
     * @return {@code true} when the live game jar renames members, i.e. the
     *         readable name is absent. Probes a member that exists in every
     *         version rather than assuming a naming scheme.
     */
    private static boolean detectObfuscatedRuntime() {
        try {
            Minecraft.class.getDeclaredMethod("tick");
            return false;
        } catch (NoSuchMethodException e) {
            return true;
        } catch (Throwable t) {
            LOGGER.warn("Could not probe Minecraft.tick for naming detection: {}", t.toString());
            return true;
        }
    }

    /**
     * Loads the table that matches the live game version.
     *
     * <p>The search lives in {@link MappingBundle}, which keys resources by
     * version ({@code mappings/<version>/...}) and falls back to the loose root
     * files a pre-bundle jar ships.
     *
     * <p>Several candidates can exist for one version — Forge's {@code .srg} and
     * Mojang's ProGuard export describe two different naming schemes — and
     * picking the wrong one fails silently, because a table that matches nothing
     * simply leaves remapping as pass-through. Each candidate is therefore
     * parsed and then scored against the live classes by {@link MappingValidator};
     * the first that describes the jar wins, and a rejected candidate is only
     * used when nothing better exists.
     */
    private static void loadMappings() {
        // Fabric is a separate path rather than another candidate: its table is not
        // a file that can be picked from the bundle, it is a composition of two
        // (ProGuard export + tiny), and the payload leg differs by how the jar was
        // reobf'd. Reusing PayloadRemap's composition is deliberate — the bytecode
        // rewriter and the annotation rewriter must resolve to the identical
        // intermediary name, or a handler binds to a method the payload never calls.
        if (runtimeIsIntermediary) {
            MappingData composed = PayloadRemap.composeIntermediaryTable(
                    Bootstrap.class.getClassLoader(), PayloadRemap.payloadIsSrg());
            if (composed != null && composed.size() > 0) {
                data = composed;
                LOGGER.info("Using composed intermediary table for Fabric runtime");
                return;
            }
            LOGGER.warn("Fabric runtime detected but no intermediary table could be composed; "
                    + "patch annotation names will stay readable and handlers will not bind");
            return;
        }
        MappingData rejected = null;
        for (MappingBundle.Candidate candidate : MappingBundle.candidates(runtimeIsObfuscated)) {
            try (InputStream is = candidate.open()) {
                if (is == null) continue;
                // Sniff the format rather than trusting the file name: the two
                // formats are structurally distinct (SRG tags its lines with
                // "MD:"/"FD:"/"CL:"/"PK:", ProGuard uses "source -> runtime").
                Sniffed sniffed = sniff(is);
                boolean srg = looksLikeSrg(sniffed.head);
                MappingData parsed = srg
                        ? MappingData.fromSrg(sniffed.stream)
                        : MappingData.fromProguard(sniffed.stream);
                if (parsed.size() == 0) {
                    // The head heuristic is only a guess, and guessing wrong on a
                    // multi-megabyte table costs the whole remap layer: re-open and
                    // parse authoritatively in the other format before giving up.
                    MappingData other = parseAs(candidate, !srg);
                    if (other == null || other.size() == 0) {
                        LOGGER.warn("Mapping candidate {} parsed to zero entries; skipping", candidate.label);
                        continue;
                    }
                    LOGGER.info("Mapping candidate {} sniffed as {}, but only parsed as {}",
                            candidate.label, srg ? "SRG" : "ProGuard", srg ? "ProGuard" : "SRG");
                    parsed = other;
                }
                double score = MappingValidator.score(parsed);
                LOGGER.info("Mapping candidate {} -> {} entries, match ratio {}",
                        candidate.label, parsed.size(), score < 0 ? "untested" : score);
                if (MappingValidator.accepts(parsed)) {
                    data = parsed;
                    LOGGER.info("Using mapping table {}", candidate.label);
                    return;
                }
                if (rejected == null) rejected = parsed;
            } catch (Exception e) {
                LOGGER.warn("Mapping candidate {} failed to load: {}", candidate.label, e.toString());
            }
        }

        if (rejected != null) {
            // No candidate matched the live jar. Keeping one is still better than
            // an empty table: a partial match remaps what it can, while an empty
            // table silently rewrites nothing at all.
            data = rejected;
            LOGGER.warn("No mapping table matched the live jar; using the first parsed one "
                    + "({} entries) so best-effort remapping still happens", data.size());
            return;
        }
        LOGGER.warn("No usable mapping table found - runtime remap disabled");
    }

    /**
     * Parses one candidate in a specific format, re-opening it.
     *
     * <p>Used as the authoritative retry when sniffing guesses wrong: the head
     * heuristic is a guess, and guessing wrong on a multi-megabyte table would
     * otherwise cost the entire remap layer.
     *
     * @return the parsed table, or {@code null} when the re-read failed
     */
    private static MappingData parseAs(MappingBundle.Candidate candidate, boolean srg) {
        try (InputStream is = candidate.open()) {
            if (is == null) return null;
            return srg ? MappingData.fromSrg(is) : MappingData.fromProguard(is);
        } catch (Exception e) {
            LOGGER.warn("Mapping candidate {} failed to re-parse: {}", candidate.label, e.toString());
            return null;
        }
    }

    /**
     * True when the first meaningful line carries an SRG tag.
     *
     * <p>SRG tables open with {@code CL:}/{@code PK:} lines and only reach their
     * first {@code MD:} tens of thousands of lines in, so testing the first bytes
     * for {@code MD:} — as an earlier revision of this method did — classified
     * every real Forge table as ProGuard and parsed it to zero entries.
     */
    private static boolean looksLikeSrg(String head) {
        for (String line : head.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            return trimmed.startsWith("MD:") || trimmed.startsWith("FD:")
                    || trimmed.startsWith("CL:") || trimmed.startsWith("PK:");
        }
        return false;
    }

    /**
     * Reads the first chunk of a stream and returns it together with a stream
     * that still yields every byte.
     *
     * <p>{@code mark}/{@code reset} is unsound here: the caller hands over an
     * arbitrary {@code InputStream} (a file, a jar entry), and any buffering
     * added here is local, so a reset rewinds only the wrapper while the
     * underlying stream stays consumed — silently dropping the sniffed prefix
     * (126 entries of a 1.20.1 ProGuard export, all of a Forge SRG table). The
     * bytes read for sniffing are kept and replayed ahead of the remainder.
     */
    private static Sniffed sniff(InputStream is) throws java.io.IOException {
        java.io.BufferedInputStream in = new java.io.BufferedInputStream(is);
        byte[] buf = new byte[4096];
        int n = 0;
        while (n < buf.length) {
            int r = in.read(buf, n, buf.length - n);
            if (r < 0) break;
            n += r;
        }
        String head = n <= 0 ? "" : new String(buf, 0, n, java.nio.charset.StandardCharsets.UTF_8);
        java.io.ByteArrayInputStream replay = new java.io.ByteArrayInputStream(buf, 0, n);
        return new Sniffed(head, new java.io.SequenceInputStream(replay, in));
    }

    /** A sniffed head together with a stream that still contains it. */
    private record Sniffed(String head, InputStream stream) {
    }

    /**
     * Map a source-named method reference to its runtime name.
     *
     * <p>Resolution order:
     * <ol>
     *   <li>Exact {@code owner/name+desc} match.</li>
     *   <li>Global {@code name+desc} fallback when uniquely mapped, which
     *       handles patches that name a subclass for an inherited member.</li>
     *   <li>The input unchanged, for runtimes that use readable names.</li>
     * </ol>
     */
    public static String remapMethod(String ownerInternalName, String sourceName, String sourceDesc) {
        if (!runtimeIsObfuscated) return sourceName;
        String exact = data.methods.get(ownerInternalName + "/" + sourceName + sourceDesc);
        if (exact != null) return exact;
        String fb = data.methodFallback.get(sourceName + sourceDesc);
        if (fb != null && !MappingData.AMBIGUOUS.equals(fb)) return fb;
        return sourceName;
    }

    /** Same idea for fields, which carry no descriptor. */
    public static String remapField(String ownerInternalName, String sourceName) {
        if (!runtimeIsObfuscated) return sourceName;
        String exact = data.fields.get(ownerInternalName + "/" + sourceName);
        if (exact != null) return exact;
        String fb = data.fieldFallback.get(sourceName);
        if (fb != null && !MappingData.AMBIGUOUS.equals(fb)) return fb;
        return sourceName;
    }

    /**
     * Translate a class internal name from source to runtime.
     *
     * <p>A vanilla jar renames classes too, so the patch index cannot be keyed
     * by the source name a {@code @Patch} annotation carries.
     */
    public static String remapClass(String sourceInternalName) {
        if (!runtimeIsObfuscated) return sourceInternalName;
        return data.remapClass(sourceInternalName);
    }

    /** Translate every class reference inside a descriptor; see {@link MappingData#remapDescriptor}. */
    public static String remapDescriptor(String sourceDesc) {
        if (!runtimeIsObfuscated) return sourceDesc;
        return data.remapDescriptor(sourceDesc);
    }

    /** @return {@code true} when the live jar renames classes, not just members. */
    public static boolean remapsClassNames() {
        return runtimeIsObfuscated && data.remapsClasses();
    }

    /** @return {@code true} when the live jar uses names that differ from source. */
    public static boolean isRuntimeObfuscated() {
        return runtimeIsObfuscated;
    }

    /** Retained for callers written against the Forge-specific spelling. */
    public static boolean isRuntimeSrg() {
        return runtimeIsObfuscated;
    }
}
