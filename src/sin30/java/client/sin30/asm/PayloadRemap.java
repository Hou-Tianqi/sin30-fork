package client.sin30.asm;

import java.io.InputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.commons.Remapper;

/**
 * Rewrites payload bytecode from the names it was built with to the names the
 * live game jar actually uses.
 *
 * <h2>Why this exists</h2>
 *
 * <p>The payload references Minecraft types and members directly in its
 * bytecode, and nothing rewrote those references. Two mechanisms were already
 * in place, and both address different halves of the problem:
 *
 * <ul>
 *   <li>{@link asm.patchify.mapping.MappingRegistry} translates the <i>string
 *       literals</i> inside patch annotations, because the build cannot rewrite
 *       strings. That decides which target methods a patch hooks.</li>
 *   <li><b>This class</b> translates the payload's own class, field and method
 *       references. That decides whether the payload can execute at all.</li>
 * </ul>
 *
 * <p>Measured on 1.20.1: with patch dispatch fixed but no payload rewrite, 186
 * of 579 payload classes named a class absent from a vanilla jar and threw
 * {@code NoClassDefFoundError} the moment any referencing method ran. After the
 * rewrite, 579/579 are clean. See {@code docs/P1-naming-chain.md}.
 *
 * <h2>The four combinations</h2>
 *
 * <p>The shipped payload is <b>SRG</b> (class names readable, members
 * {@code m_91383_}) because {@code reobfJar} runs before packaging. The live jar
 * is either Forge (same SRG) or vanilla (ProGuard: {@code enn}, {@code s}).
 * Along with an unshipped mojmap payload this gives four cases, and only two
 * need work:
 *
 * <table>
 *   <caption>payload naming against runtime naming</caption>
 *   <tr><th>payload</th><th>runtime</th><th>action</th></tr>
 *   <tr><td>SRG</td><td>Forge (SRG)</td><td>none — this is the shipped Forge path</td></tr>
 *   <tr><td>SRG</td><td>vanilla (ProGuard)</td><td>compose {@code SRG -> mojmap -> ProGuard}</td></tr>
 *   <tr><td>mojmap</td><td>Forge (SRG)</td><td>{@code mapping.srg}</td></tr>
 *   <tr><td>mojmap</td><td>vanilla (ProGuard)</td><td>{@code client_mappings.txt}</td></tr>
 * </table>
 *
 * <p>No single Mojang file maps SRG to ProGuard, so the vanilla case composes
 * two tables: it inverts {@code mapping.srg} (mojmap to SRG) and chains it into
 * {@code client_mappings.txt} (mojmap to ProGuard). Both files ship with the
 * client, so nothing extra is downloaded.
 *
 * <h2>Why it cannot link against Minecraft</h2>
 *
 * <p>This runs from {@code client.sin30.dll.ModuleInit} <i>before</i> the payload
 * is defined on the game loader, and it is itself loaded by the throwaway
 * {@code URLClassLoader} that ModuleInit lives in. Any Minecraft type in a
 * signature, field or method body here would resolve through that loader — and
 * on a vanilla runtime those names do not exist, which is the exact failure
 * being repaired. Everything below therefore touches only {@code java.*}, ASM
 * and Log4j.
 *
 * <p>For the same reason runtime naming is probed by asking the loader for a
 * <i>resource</i> rather than evaluating {@code Minecraft.class}: a class literal
 * is itself a bytecode reference to the type.
 */
public final class PayloadRemap {
    private static final Logger LOGGER = LogManager.getLogger("PayloadRemap");

    /** Resource path of the class whose presence marks a readable-class runtime. */
    private static final String READABLE_PROBE = "net/minecraft/client/Minecraft.class";

    /**
     * Resource path marking a Fabric runtime, whose jar is remapped to
     * intermediary names.
     *
     * <p>Neither the readable probe nor a ProGuard table can identify this case:
     * the class exists but under {@code net/minecraft/class_310}, which is not a
     * ProGuard name either, so without this probe Fabric fell through to the
     * "obfuscated" branch and had a ProGuard table applied to intermediary
     * bytecode — every lookup missed and the payload stayed unlinked.
     */
    private static final String INTERMEDIARY_PROBE = "net/minecraft/class_310.class";

    /**
     * The version whose names the payload bytecode was compiled against.
     *
     * <p>The payload is built once, against the baseline ({@code 1.20.1})
     * names, and then shipped to every target. A Fabric install remaps its jar to
     * intermediary names, so the {@code readable -> intermediary} chain must be
     * anchored at <i>this baseline</i>: the ProGuard export and the tiny table
     * are joined through the baseline's official names, and the resulting
     * intermediary ids are stable across versions by design. Using the running
     * version for those two legs instead breaks every reference whose readable
     * name or descriptor changed after the baseline, which is exactly the gap a
     * cross-version probe measured as {@code M-ID-GONE}/{@code M-DESC-CHANGED}.
     */
    private static final String INTERMEDIARY_BASE = "1.20.1";

    /**
     * Marks which naming the packaged payload uses.
     *
     * <p>Written by the build right after {@code reobfJar} runs, because that is
     * the step that decides it. Detecting it here by inspection would mean
     * guessing from member-name shape, and a wrong guess silently produces a
     * payload that links against nothing.
     */
    static final String NAMING_RESOURCE = "sin30-payload-naming.txt";

    private PayloadRemap() {
    }

    /**
     * Builds the remapper for the live runtime, or returns {@code null} when the
     * payload already matches it.
     *
     * @param gameLoader loader that owns the game classes; used both to probe the
     *                   live naming scheme and to locate mapping resources
     * @return a remapper to apply to every payload class before definition, or
     *         {@code null} when no rewrite is needed
     */
    public static Remapper forRuntime(ClassLoader gameLoader) {
        try {
            boolean runtimeReadable = isReadableRuntime(gameLoader);
            boolean runtimeIntermediary = isIntermediaryRuntime(gameLoader);
            String payloadNaming = payloadNaming();
            LOGGER.info("Payload naming = {}, runtime = {}", payloadNaming,
                    runtimeIntermediary ? "intermediary" : runtimeReadable ? "readable" : "obfuscated");

            if (runtimeReadable && "mojmap".equals(payloadNaming)) {
                LOGGER.info("Payload already matches the live jar; no rewrite");
                return null;
            }
            // Fabric comes first: its runtime is neither readable nor ProGuard, and
            // both of the branches below would pick the wrong table for it.
            if (runtimeIntermediary) {
                return toIntermediary(gameLoader, "srg".equals(payloadNaming));
            }
            if (!runtimeReadable && "srg".equals(payloadNaming)) {
                return srgToProguard(gameLoader);
            }
            // The remaining two cases each need exactly one shipped table.
            return fromTable(runtimeReadable ? "mapping.srg" : "client_mappings.txt",
                    payloadNaming, runtimeReadable, gameLoader);
        } catch (Throwable t) {
            // A failure here must not abort the bootstrap: an unrewritten payload
            // at least yields a clear linkage error, while throwing would hide it
            // behind a bootstrap failure.
            LOGGER.error("Could not build payload remapper", t);
            return null;
        }
    }

    /**
     * Composes {@code SRG -> mojmap -> ProGuard} for the shipped payload on a
     * vanilla jar.
     *
     * <p>{@code mapping.srg} is stored as mojmap to SRG, so it is inverted here.
     * Class names are left alone by reobf (every {@code CL:} line is identity),
     * which is why the owner in an SRG member key is already the mojmap owner and
     * can be used to join the two tables directly.
     */
    private static Remapper srgToProguard(ClassLoader gameLoader) {
        MappingData mojmapToSrg = load("mapping.srg");
        MappingData mojmapToProguard = load("client_mappings.txt");
        if (mojmapToSrg == null || mojmapToProguard == null) {
            LOGGER.error("Vanilla runtime needs both mapping.srg and client_mappings.txt; "
                    + "payload will not be rewritten");
            return null;
        }

        Map<String, String> methods = new HashMap<>();
        for (Map.Entry<String, String> e : mojmapToSrg.methods.entrySet()) {
            // key is mojmapOwner/mojmapName+mojmapDesc
            String key = e.getKey();
            String srgName = e.getValue();
            // The key is "<mojmap owner>/<mojmap name><mojmap descriptor>", so the
            // owner boundary is the last slash *before* the parameter list — the
            // descriptor carries slashes of its own. Splitting on the first slash
            // truncates the owner to "net" and silently produces keys that can
            // never match.
            int paren = key.indexOf('(');
            if (paren < 0) continue;
            int slash = key.lastIndexOf('/', paren);
            if (slash < 0) continue;
            String owner = key.substring(0, slash);
            String srcName = key.substring(slash + 1, paren);
            String srcDesc = key.substring(paren);
            // ProGuard leaves a member untouched when its name is already unique
            // enough, and MappingData drops those identity rows. Absence from the
            // ProGuard table therefore means "the runtime keeps the mojmap name",
            // not "unknown" — falling through here would leak the SRG name
            // (m_13731_) into a payload that must call accept().
            String pgName = mojmapToProguard.methods.get(key);
            if (pgName == null) pgName = srcName;
            String liveDesc = mojmapToProguard.remapDescriptor(srcDesc);
            // Keyed by the descriptor as it appears in the shipped payload (SRG
            // members, mojmap class names) and again after class renaming, since
            // ASM calls the lookup with whichever form is current.
            methods.put(owner + "/" + srgName + srcDesc, pgName);
            methods.put(owner + "/" + srgName + liveDesc, pgName);
        }

        Map<String, String> fields = new HashMap<>();
        for (Map.Entry<String, String> e : mojmapToSrg.fields.entrySet()) {
            int slash = e.getKey().lastIndexOf('/');
            if (slash < 0) continue;
            // Same identity fallback as the method table: a field ProGuard did not
            // rename keeps its mojmap name at runtime.
            String pgName = mojmapToProguard.fields.get(e.getKey());
            if (pgName == null) pgName = e.getKey().substring(slash + 1);
            fields.put(e.getKey().substring(0, slash) + "/" + e.getValue(), pgName);
        }

        LOGGER.info("Composed SRG->ProGuard table: {} methods, {} fields", methods.size(), fields.size());
        return new TableRemapper(mojmapToProguard, methods, fields,
                new Hierarchy(mojmapToProguard, gameLoader));
    }

    /**
     * Composes {@code (SRG|mojmap) -> mojmap -> official -> intermediary} for a
     * Fabric runtime.
     *
     * <h2>Why three tables and not one</h2>
     *
     * <p>No single shipped file spans the whole gap. The payload is compiled
     * against readable names ({@code net/minecraft/client/Minecraft},
     * {@code tick}), reobf turns the members into SRG ({@code m_91383_}) while
     * leaving class names readable, and Fabric's runtime uses neither: its loader
     * remaps the game jar to intermediary ({@code net/minecraft/class_310},
     * {@code method_1551}).
     *
     * <p>The three tables meet at well-defined points, which is what makes the
     * chain possible at all:
     *
     * <ul>
     *   <li>{@code mapping.srg} is readable names to SRG, so it is inverted first
     *       to recover the readable member name the payload was written with.</li>
     *   <li>{@code client_mappings.txt} is readable names to official
     *       (ProGuard), with descriptors written in readable types.</li>
     *   <li>{@code mappings.tiny} is official to intermediary, with descriptors
     *       written in official types — exactly the form the ProGuard table
     *       produces, which is why the two compose.</li>
     * </ul>
     *
     * <p>Every stage falls back to identity when a name is absent. That is not
     * laziness: all three exporters drop rows whose name is unchanged, so
     * "absent" means "kept its name", and treating it as unknown would leave
     * readable names in a jar that has none.
     */
    private static Remapper toIntermediary(ClassLoader gameLoader, boolean srgPayload) {
        MappingData table = composeIntermediaryTable(gameLoader, srgPayload);
        if (table == null) return null;
        // The hierarchy walker reads live class resources by their runtime name, so
        // it has to be given a table whose class side lands on intermediary names.
        return new TableRemapper(table, table.methods, table.fields,
                new Hierarchy(table, gameLoader));
    }

    /**
     * Builds the {@code readable -> intermediary} table without wrapping it in a
     * remapper.
     *
     * <p>Shared with {@link Bootstrap}, which needs the same table for a
     * different job: this class rewrites the payload's <i>bytecode</i> references,
     * while Bootstrap rewrites the <i>string literals</i> inside {@code @Patch}
     * annotations. Both must resolve to the identical intermediary name, so they
     * must be built from one implementation — a second, separately written chain
     * is how a payload ends up with bytecode calling {@code method_1551} while its
     * patch handler still names {@code tick}, which links cleanly and then never
     * fires.
     *
     * @return the table, or {@code null} when a needed mapping file is missing
     */
    static MappingData composeIntermediaryTable(ClassLoader gameLoader, boolean srgPayload) {
        // Both legs are anchored to the baseline the payload was compiled
        // against, not to the running game version. The payload references
        // baseline readable names, so the ProGuard export that turns them into
        // official names, and the tiny table that turns those official names
        // into intermediary ids, must come from the same baseline. The
        // intermediary ids they produce are stable across Fabric versions, so
        // anchoring once here is what lets the single payload target the whole
        // range. (load() below takes its version from the game, which is
        // correct for the vanilla/Forge paths but wrong here.)
        MappingData readableToOfficial = loadForVersion("client_mappings.txt");
        MappingData officialToIntermediary = loadTinyForVersion();
        if (readableToOfficial == null || officialToIntermediary == null) {
            LOGGER.error("Fabric runtime needs baseline {} client_mappings.txt and mappings.tiny; "
                    + "payload will not be rewritten", INTERMEDIARY_BASE);
            return null;
        }
        // Only a reobf'd payload needs the SRG leg; a mojmap one already carries
        // the readable member names the ProGuard table is keyed by. mapping.srg
        // is the Forge release table and lives at the resource root, so it is
        // loaded without a version prefix.
        MappingData readableToSrg = srgPayload ? load("mapping.srg") : null;
        if (srgPayload && readableToSrg == null) {
            LOGGER.error("Payload is SRG-named but mapping.srg is unavailable; "
                    + "payload will not be rewritten");
            return null;
        }

        Map<String, String> classes = new HashMap<>(Math.max(16, readableToOfficial.classes.size() * 2));
        for (Map.Entry<String, String> e : readableToOfficial.classes.entrySet()) {
            String official = e.getValue();
            String intermediary = officialToIntermediary.classes.get(official);
            classes.put(e.getKey(), intermediary != null ? intermediary : official);
        }

        Map<String, String> methods = new HashMap<>();
        if (srgPayload) {
            for (Map.Entry<String, String> e : readableToSrg.methods.entrySet()) {
                // key = readableOwner/readableName+readableDesc, value = srgName
                String key = e.getKey();
                int paren = key.indexOf('(');
                if (paren < 0) continue;
                int slash = key.lastIndexOf('/', paren);
                if (slash < 0) continue;
                String owner = key.substring(0, slash);
                String readableName = key.substring(slash + 1, paren);
                String readableDesc = key.substring(paren);
                putIntermediaryMethod(methods, readableToOfficial, officialToIntermediary,
                        owner, readableName, readableDesc, e.getValue());
            }
        } else {
            for (Map.Entry<String, String> e : readableToOfficial.methods.entrySet()) {
                String key = e.getKey();
                int paren = key.indexOf('(');
                if (paren < 0) continue;
                int slash = key.lastIndexOf('/', paren);
                if (slash < 0) continue;
                String owner = key.substring(0, slash);
                String readableName = key.substring(slash + 1, paren);
                String readableDesc = key.substring(paren);
                putIntermediaryMethod(methods, readableToOfficial, officialToIntermediary,
                        owner, readableName, readableDesc, readableName);
            }
        }

        Map<String, String> fields = new HashMap<>();
        if (srgPayload) {
            for (Map.Entry<String, String> e : readableToSrg.fields.entrySet()) {
                int slash = e.getKey().lastIndexOf('/');
                if (slash < 0) continue;
                putIntermediaryField(fields, readableToOfficial, officialToIntermediary,
                        e.getKey().substring(0, slash), e.getKey().substring(slash + 1),
                        e.getValue());
            }
        } else {
            for (Map.Entry<String, String> e : readableToOfficial.fields.entrySet()) {
                int slash = e.getKey().lastIndexOf('/');
                if (slash < 0) continue;
                String readableName = e.getKey().substring(slash + 1);
                putIntermediaryField(fields, readableToOfficial, officialToIntermediary,
                        e.getKey().substring(0, slash), readableName, readableName);
            }
        }

        LOGGER.info("Composed {}->intermediary table: {} classes, {} methods, {} fields",
                srgPayload ? "SRG" : "mojmap", classes.size(), methods.size(), fields.size());
        // The table's class side already lands on intermediary names, which is what
        // the hierarchy walker needs: it reads live class resources by that name.
        MappingData composed = new MappingData();
        composed.classes.putAll(classes);
        composed.methods.putAll(methods);
        composed.fields.putAll(fields);
        return composed;
    }

    /**
     * Records one method under both the payload descriptor and the descriptor
     * after class renaming.
     *
     * <p>ASM calls {@code mapMethodName} with whatever descriptor the class
     * currently carries, and the payload mixes both forms: its own references are
     * written in readable types while a class already rewritten in place carries
     * intermediary ones. Keying only one form leaves the other unremapped.
     */
    private static void putIntermediaryMethod(Map<String, String> out,
                                              MappingData readableToOfficial,
                                              MappingData officialToIntermediary,
                                              String readableOwner, String readableName,
                                              String readableDesc, String payloadName) {
        String officialOwner = readableToOfficial.remapClass(readableOwner);
        String officialName = readableToOfficial.methods.get(
                readableOwner + "/" + readableName + readableDesc);
        if (officialName == null) officialName = readableName;
        String officialDesc = readableToOfficial.remapDescriptor(readableDesc);
        String intermediaryName = officialToIntermediary.methods.get(
                officialOwner + "/" + officialName + officialDesc);
        if (intermediaryName == null) {
            // The tiny table records a member only under the class that *declares*
            // it. The ProGuard export lists the same member again under every
            // overriding subclass, so a method read from a subclass owner has no
            // tiny row at that owner. Falling back to the official name here ("a")
            // would leave a ProGuard name in an intermediary jar, where the method
            // is actually called by its declaring owner's intermediary name
            // (method_XXXX). Mojang keeps one official name for a whole override
            // chain, so the bare-name+desc fallback — populated while the tiny
            // table was parsed — resolves to the declaring owner's name unless the
            // same official name+desc is shared by unrelated methods.
            String fallback = officialToIntermediary.methodFallback.get(officialName + officialDesc);
            if (fallback == null || MappingData.AMBIGUOUS.equals(fallback)) {
                // Unresolvable without walking the hierarchy; leave it unmapped so
                // the bytecode rewriter's Hierarchy.resolveMethod handles it.
                return;
            }
            intermediaryName = fallback;
        }
        String intermediaryDesc = officialToIntermediary.remapDescriptor(officialDesc);

        out.put(readableOwner + "/" + payloadName + readableDesc, intermediaryName);
        out.put(readableOwner + "/" + payloadName + intermediaryDesc, intermediaryName);
        // Third key: the readable spelling itself.
        //
        // Two different callers ask this table for a name. ClassRemapper asks with
        // whatever the payload bytes carry, which is payloadName. Bootstrap asks
        // with what a @Patch annotation says, and an annotation always spells the
        // readable name ("tick") even when the payload was reobf'd to SRG
        // ("m_91383_"). Without this key Bootstrap's lookup misses on exactly the
        // reobf'd payload that needs remapping most, returns the readable name
        // unchanged, and every patch handler silently fails to bind.
        //
        // It cannot shadow a payload lookup: the owner here is always a game class
        // (net/minecraft/...), while payload owners are client/sin30/... and
        // asm/patchify/...
        if (!readableName.equals(payloadName)) {
            out.put(readableOwner + "/" + readableName + readableDesc, intermediaryName);
        }
    }

    private static void putIntermediaryField(Map<String, String> out,
                                             MappingData readableToOfficial,
                                             MappingData officialToIntermediary,
                                             String readableOwner, String readableName,
                                             String payloadName) {
        String officialOwner = readableToOfficial.remapClass(readableOwner);
        String officialName = readableToOfficial.fields.get(readableOwner + "/" + readableName);
        if (officialName == null) officialName = readableName;
        String intermediaryName = officialToIntermediary.fields.get(officialOwner + "/" + officialName);
        if (intermediaryName == null) {
            // Same declaration-owner issue as putIntermediaryMethod: the tiny table
            // lists a field only under the class that declares it, and the official
            // name is a ProGuard identifier that an intermediary jar never uses.
            String fallback = officialToIntermediary.fieldFallback.get(officialName);
            if (fallback == null || MappingData.AMBIGUOUS.equals(fallback)) {
                return;
            }
            intermediaryName = fallback;
        }
        out.put(readableOwner + "/" + payloadName, intermediaryName);
        // See putIntermediaryMethod: Bootstrap queries with the readable spelling
        // an annotation carries, the transformer with the payload's own.
        if (!readableName.equals(payloadName)) {
            out.put(readableOwner + "/" + readableName, intermediaryName);
        }
    }

    /**
     * Loads the baseline's {@code mappings.tiny} by way of
     * {@link MappingBundle#candidatesForVersion}, which pins the bundle to
     * {@link #INTERMEDIARY_BASE} rather than the running game version.
     *
     * <p>Separate from {@link #load(String)} because that one dispatches between
     * only two formats by sniffing a head; tiny is tab-separated and announces
     * itself in its first line, so it must not be fed to either of those parsers.
     */
    private static MappingData loadTinyForVersion() {
        for (MappingBundle.Candidate candidate : MappingBundle.candidatesForVersion(INTERMEDIARY_BASE, true)) {
            if (!candidate.label.endsWith(".tiny")) continue;
            try (InputStream is = candidate.open()) {
                if (is == null) continue;
                MappingData parsed = MappingData.fromTiny(is);
                if (parsed.size() > 0) {
                    LOGGER.info("Loaded intermediary table {} ({} entries)",
                            candidate.label, parsed.size());
                    return parsed;
                }
            } catch (Exception e) {
                LOGGER.warn("Intermediary candidate {} failed: {}", candidate.label, e.toString());
            }
        }
        LOGGER.error("Intermediary mappings.tiny not found for baseline {}", INTERMEDIARY_BASE);
        return null;
    }

    /**
     * Loads one named table from the baseline bundle, for the intermediary
     * chain only. This is the version-pinned counterpart to {@link #load(String)};
     * the two must not be mixed because the baseline ProGuard export and tiny
     * table have to describe the same names.
     */
    private static MappingData loadForVersion(String fileName) {
        for (MappingBundle.Candidate candidate : MappingBundle.candidatesForVersion(INTERMEDIARY_BASE, true)) {
            if (!candidate.label.endsWith(fileName)) continue;
            try (InputStream is = candidate.open()) {
                if (is == null) continue;
                Sniffed sniffed = sniff(is);
                MappingData parsed = looksLikeSrg(sniffed.head)
                        ? MappingData.fromSrg(sniffed.stream)
                        : MappingData.fromProguard(sniffed.stream);
                if (parsed.size() > 0) {
                    LOGGER.info("Loaded baseline mapping table {} ({} entries)", candidate.label, parsed.size());
                    return parsed;
                }
                MappingData retried = looksLikeSrg(sniffed.head)
                        ? null
                        : MappingData.fromSrg(reopen(candidate));
                if (retried != null && retried.size() > 0) {
                    LOGGER.info("Loaded baseline mapping table {} as SRG after a ProGuard mis-sniff ({} entries)",
                            candidate.label, retried.size());
                    return retried;
                }
            } catch (Exception e) {
                LOGGER.warn("Baseline mapping candidate {} failed: {}", candidate.label, e.toString());
            }
        }
        LOGGER.error("Baseline mapping table {} not found", fileName);
        return null;
    }

    /** Uses a single shipped table, for a payload whose naming already matches its shape. */
    private static Remapper fromTable(String tableName, String payloadNaming,
                                      boolean runtimeReadable, ClassLoader gameLoader) {
        MappingData table = load(tableName);
        if (table == null) {
            LOGGER.error("Runtime needs {} but it is unavailable; payload will not be rewritten", tableName);
            return null;
        }
        LOGGER.info("Rewriting {} payload through {}", payloadNaming, tableName);
        return new TableRemapper(table, table.methods, table.fields,
                new Hierarchy(table, gameLoader));
    }

    /** Loads one named table, preferring the versioned bundle copy. */
    private static MappingData load(String fileName) {
        for (MappingBundle.Candidate candidate : MappingBundle.candidates(true)) {
            if (!candidate.label.endsWith(fileName)) continue;
            try (InputStream is = candidate.open()) {
                if (is == null) continue;
                Sniffed sniffed = sniff(is);
                MappingData parsed = looksLikeSrg(sniffed.head)
                        ? MappingData.fromSrg(sniffed.stream)
                        : MappingData.fromProguard(sniffed.stream);
                if (parsed.size() > 0) {
                    LOGGER.info("Loaded mapping table {} ({} entries)", candidate.label, parsed.size());
                    return parsed;
                }
                // A sniff that guessed wrong yields zero entries rather than an error, so
                // retry the other parser before giving up on this candidate.
                MappingData retried = looksLikeSrg(sniffed.head)
                        ? null
                        : MappingData.fromSrg(reopen(candidate));
                if (retried != null && retried.size() > 0) {
                    LOGGER.info("Loaded mapping table {} as SRG after a ProGuard mis-sniff ({} entries)",
                            candidate.label, retried.size());
                    return retried;
                }
            } catch (Exception e) {
                LOGGER.warn("Mapping candidate {} failed: {}", candidate.label, e.toString());
            }
        }
        LOGGER.error("Mapping table {} not found", fileName);
        return null;
    }

    /** Re-opens a candidate for the retry path; {@code null} when the stream is gone. */
    private static InputStream reopen(MappingBundle.Candidate candidate) {
        try {
            return candidate.open();
        } catch (Exception e) {
            return null;
        }
    }

    /** @return {@code true} when the shipped payload carries SRG member names. */
    static boolean payloadIsSrg() {
        return "srg".equals(payloadNaming());
    }

    /** @return {@code "srg"} or {@code "mojmap"}, from the build-written marker. */
    private static String payloadNaming() {
        try (InputStream is = openResource(NAMING_RESOURCE)) {
            if (is != null) {
                String v = new String(is.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim();
                if (v.startsWith("mojmap") || v.startsWith("srg")) {
                    return v.startsWith("mojmap") ? "mojmap" : "srg";
                }
            }
        } catch (Exception ignored) {
            // Fall through to the default below.
        }
        // reobfJar is part of the standard chain, so SRG is the safe assumption:
        // it is also what an absent marker meant before the marker existed.
        return "srg";
    }

    /**
     * @return {@code true} when the live jar carries readable class names,
     *         detected by the presence of the class <i>resource</i>
     */
    private static boolean isReadableRuntime(ClassLoader gameLoader) {
        if (gameLoader != null && gameLoader.getResource(READABLE_PROBE) != null) {
            return true;
        }
        ClassLoader own = PayloadRemap.class.getClassLoader();
        return own != null && own.getResource(READABLE_PROBE) != null;
    }

    /**
     * @return {@code true} when the live runtime hands out intermediary class
     *         names, which is what Fabric's loader produces
     *
     * <p>{@code class_310} is used as the marker because it is the client class
     * under that naming on every Fabric version from 1.14 to 1.21.x — the number
     * is assigned from a fixed registry rather than derived from the obfuscated
     * name, so it survives the renames that make {@code enn} become {@code gfj}.
     * A runtime that is merely obfuscated will fail both this probe and the
     * readable one, and is handled by the ProGuard branch.
     *
     * <p>Resolution goes through {@code Class.forName} rather than
     * {@code getResource}, because Fabric does <b>not</b> rewrite the version jar
     * on disk: on a Fabric installation the jar still holds the obfuscated
     * entries ({@code net/minecraft/client/main/Main.class} is present because it
     * is never obfuscated, but there is no {@code net/minecraft/class_310.class}
     * entry to find). The rename to intermediary happens inside the loader's
     * {@code findClass} at load time, so only a load probe can see it. Using the
     * resource probe made every Fabric launch look "obfuscated" and got a
     * ProGuard table applied to intermediary bytecode, where every lookup missed
     * and the payload silently stayed unlinked.
     *
     * <p>{@code initialize=false} keeps this free of side effects: the class is
     * linked but its static initialiser never runs, so probing cannot alter game
     * state. The name is a string literal on purpose — a static reference would
     * make the payload link against a class that exists on no obfuscated runtime.
     */
    private static boolean isIntermediaryRuntime(ClassLoader gameLoader) {
        String probeClass = INTERMEDIARY_PROBE.substring(0, INTERMEDIARY_PROBE.length() - ".class".length())
                .replace('/', '.');
        for (ClassLoader loader : new ClassLoader[]{gameLoader, PayloadRemap.class.getClassLoader()}) {
            if (loader == null) continue;
            try {
                Class.forName(probeClass, false, loader);
                return true;
            } catch (Throwable ignored) {
                // Not this loader's naming; try the next one.
            }
        }
        return false;
    }

    /** Opens a resource from the classpath, then from the extracted resource directory. */
    private static InputStream openResource(String relative) {
        for (String name : new String[]{"/" + relative, relative}) {
            InputStream cp = PayloadRemap.class.getResourceAsStream(name);
            if (cp != null) return cp;
        }
        String dir = System.getProperty("svc.resources");
        if (dir == null) return null;
        java.io.File f = new java.io.File(dir, relative);
        if (!f.isFile()) return null;
        try {
            return new java.io.FileInputStream(f);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * True when the first meaningful line carries an SRG tag.
     *
     * <p>A real table opens with {@code CL:}/{@code PK:} lines and only reaches its
     * first {@code MD:} thousands of lines in, so testing for a leading {@code MD:}
     * misclassifies every Forge table as ProGuard.
     */
    private static boolean looksLikeSrg(String head) {
        for (String line : head.split("\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            return trimmed.startsWith("MD:") || trimmed.startsWith("FD:")
                    || trimmed.startsWith("CL:") || trimmed.startsWith("PK:");
        }
        return false;
    }

    /**
     * Reads a prefix for format sniffing and returns it with a stream that still
     * yields every byte.
     *
     * <p>{@code mark}/{@code reset} is unsound here: the caller hands over a file or
     * jar entry, and any buffering added locally would let a reset rewind only the
     * wrapper while the underlying stream stays consumed, silently dropping the
     * sniffed prefix. The bytes are kept and replayed ahead of the remainder.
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
     * Applies class renaming plus explicit member tables.
     *
     * <p>Member lookup is separate from class renaming because the two tables can
     * come from different files, and because ASM passes the <i>original</i>
     * descriptor to {@code mapMethodName}, so lookups are keyed by source form.
     */
    private static final class TableRemapper extends Remapper {
        private final MappingData classes;
        private final Map<String, String> methods;
        private final Map<String, String> fields;
        /** Resolves members a subclass calls but a superclass declares; may be absent. */
        private final Hierarchy hierarchy;

        TableRemapper(MappingData classes, Map<String, String> methods, Map<String, String> fields) {
            this(classes, methods, fields, null);
        }

        TableRemapper(MappingData classes, Map<String, String> methods, Map<String, String> fields,
                      Hierarchy hierarchy) {
            this.classes = classes;
            this.methods = methods;
            this.fields = fields;
            this.hierarchy = hierarchy;
        }

        @Override
        public String map(String internalName) {
            return classes.remapClass(internalName);
        }

        @Override
        public String mapMethodName(String owner, String name, String descriptor) {
            String mapped = methods.get(owner + "/" + name + descriptor);
            if (mapped != null) return mapped;
            return hierarchy == null ? name : hierarchy.resolveMethod(owner, name, descriptor, methods, name);
        }

        @Override
        public String mapFieldName(String owner, String name, String descriptor) {
            String mapped = fields.get(owner + "/" + name);
            if (mapped != null) return mapped;
            return hierarchy == null ? name : hierarchy.resolveField(owner, name, fields, name);
        }
    }

    /**
     * Walks a class's superclasses and interfaces looking for the declaration of
     * a member the caller named on a subclass.
     *
     * <h2>Why this is needed</h2>
     *
     * <p>A mapping table lists a member only under the class that <i>declares</i>
     * it. Callers, however, name whatever class their own bytecode referenced:
     * {@code DynamicTexture.setFilter} appears in a payload that calls it on a
     * {@code DynamicTexture}, while ProGuard renamed it on {@code AbstractTexture}
     * as {@code fug.a}. An exact-key lookup therefore misses, the original name
     * survives into a class that has no such member, and the call fails at link
     * time with a {@code NoSuchMethodError} — or, worse here, is silently left
     * unremapped and resolves against the wrong member.
     *
     * <h2>Why it reads class files instead of reflecting</h2>
     *
     * <p>This runs before the payload is defined, from a loader that must never
     * link against Minecraft (see the class comment). Reflection would need the
     * type; reading the live class's bytes as a <i>resource</i> does not. The
     * superclass name inside those bytes is a runtime name, so it is translated
     * back through the inverse of the same class table that produced it.
     */
    private static final class Hierarchy {
        private final MappingData table;
        private final ClassLoader loader;
        /** Source name -> direct parents in source naming; empty means "no more parents". */
        private final Map<String, List<String>> parents = new HashMap<>();
        /** Source name -> ancestry in source naming; empty means "no known parents". */
        private final Map<String, List<String>> ancestry = new HashMap<>();
        /** Runtime name -> source name, built once from the class table. */
        private Map<String, String> runtimeToSource;

        Hierarchy(MappingData table, ClassLoader loader) {
            this.table = table;
            this.loader = loader;
        }

        /** @return the mapped name, or {@code fallback} when no ancestor declares the member. */
        String resolveMethod(String owner, String name, String descriptor,
                             Map<String, String> methods, String fallback) {
            for (String ancestor : ancestorsOf(owner)) {
                String mapped = methods.get(ancestor + "/" + name + descriptor);
                if (mapped != null) return mapped;
            }
            return fallback;
        }

        /** @return the mapped name, or {@code fallback} when no ancestor declares the member. */
        String resolveField(String owner, String name, Map<String, String> fields, String fallback) {
            for (String ancestor : ancestorsOf(owner)) {
                String mapped = fields.get(ancestor + "/" + name);
                if (mapped != null) return mapped;
            }
            return fallback;
        }

        /**
         * Breadth-first walk of the ancestry, nearest declaration wins.
         *
         * <p>Visited classes are dropped rather than re-queued: a class that
         * implements two interfaces sharing a common superinterface would
         * otherwise be visited twice, and a malformed hierarchy would loop.
         */
        private List<String> ancestorsOf(String owner) {
            List<String> cached = ancestry.get(owner);
            if (cached != null) return cached;
            List<String> order = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            ArrayDeque<String> queue = new ArrayDeque<>();
            queue.add(owner);
            seen.add(owner);
            while (!queue.isEmpty()) {
                String current = queue.poll();
                for (String parent : directParentsOf(current)) {
                    if (!seen.add(parent)) continue;
                    order.add(parent);
                    queue.add(parent);
                }
            }
            ancestry.put(owner, order);
            return order;
        }

        private List<String> directParentsOf(String sourceName) {
            List<String> cached = parents.get(sourceName);
            if (cached != null) return cached;
            List<String> resolved = List.of();
            String runtimeName = table.remapClass(sourceName);
            if (loader != null && runtimeName != null) {
                try (InputStream is = loader.getResourceAsStream(runtimeName + ".class")) {
                    if (is != null) {
                        ClassReader reader = new ClassReader(is.readAllBytes());
                        List<String> found = new ArrayList<>(3);
                        String superName = reader.getSuperName();
                        if (superName != null) found.add(toSource(superName));
                        for (String itf : reader.getInterfaces()) found.add(toSource(itf));
                        resolved = found;
                    }
                } catch (Throwable t) {
                    // A class that cannot be read simply has no known parents; the
                    // lookup then falls back to the caller's original name, which
                    // is what an unreadable hierarchy has always produced.
                    LOGGER.debug("Hierarchy read failed for {}: {}", sourceName, t.toString());
                }
            }
            parents.put(sourceName, resolved);
            return resolved;
        }

        /** @return the source name for a runtime name, or the runtime name when unmapped. */
        private String toSource(String runtimeName) {
            if (runtimeToSource == null) {
                Map<String, String> inverse = new HashMap<>(Math.max(16, table.classes.size() * 2));
                for (Map.Entry<String, String> e : table.classes.entrySet()) {
                    inverse.putIfAbsent(e.getValue(), e.getKey());
                }
                runtimeToSource = inverse;
            }
            String source = runtimeToSource.get(runtimeName);
            return source != null ? source : runtimeName;
        }
    }
}
