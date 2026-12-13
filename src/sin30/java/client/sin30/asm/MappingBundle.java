package client.sin30.asm;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Locates the mapping files that could describe the <b>running</b> game version.
 *
 * <p>P1 de-Forge work turned the mapping layer from "one hard-coded Forge file"
 * into a version-keyed bundle, because the same payload now has to serve three
 * naming schemes that no single file can describe:
 *
 * <ul>
 *   <li><b>Forge / NeoForge releases</b> — {@code mapping.srg}.</li>
 *   <li><b>Vanilla releases</b> — Mojang's ProGuard export,
 *       {@code client_mappings.txt}.</li>
 *   <li><b>Unobfuscated runtimes</b> (NeoForge 1.20.2+, the
 *       {@code 1.21.11_unobfuscated} variant, a dev workspace) — no table at
 *       all; names already match the source.</li>
 * </ul>
 *
 * <h2>Bundle layout</h2>
 *
 * <pre>
 * mappings/&lt;version&gt;/client_mappings.txt   (vanilla)
 * mappings/&lt;version&gt;/mapping.srg           (Forge)
 * </pre>
 *
 * <p>A version directory may hold either format, both, or neither. The format is
 * sniffed by the parser rather than trusted from the name, and when a version
 * ships several tables the caller picks between them by checking which one
 * actually describes the live jar (see {@link MappingValidator}) — a bundle can
 * contain a Forge table and a vanilla table for the same version, and choosing
 * wrong is silent.
 *
 * <h2>Resolution order</h2>
 *
 * <ol>
 *   <li>Explicit override — {@code -Dsin30.mappings=<file>} wins unconditionally,
 *       which is what a packaging or test harness uses to pin a table.</li>
 *   <li>Versioned bundle — {@code mappings/<version>/...}, looked up on the
 *       classpath and then in the extracted resource directory
 *       ({@code svc.resources}).</li>
 *   <li>Legacy loose files at the resource root ({@code /mapping.srg}, then
 *       {@code /client_mappings.txt}), so a jar built before the bundle existed
 *       still works.</li>
 * </ol>
 *
 * <p>Both the classpath and the extracted directory are consulted because on
 * the native injection path our classes are defined into the <i>game</i> class
 * loader, which cannot see resources of the throwaway {@code URLClassLoader}
 * that owns the jar entry.
 */
final class MappingBundle {
    private static final Logger LOGGER = LogManager.getLogger("MappingBundle");

    /** Overrides version detection outright; a file path, not a resource name. */
    static final String OVERRIDE_PROP = "sin30.mappings";

    /** Cache of the detected version; resolution is idempotent per process. */
    private static volatile String version;

    private MappingBundle() {
    }

    /**
     * One addressable mapping file. Opening is deferred so a candidate that the
     * validator rejects never costs a second read.
     */
    static final class Candidate {
        /** Resource name or absolute path, for logging. */
        final String label;
        /** {@code true} when {@link #label} is a filesystem path. */
        private final boolean path;

        Candidate(String label, boolean path) {
            this.label = label;
            this.path = path;
        }

        InputStream open() {
            return path ? openFile(new File(label)) : openResource(label);
        }
    }

    /**
     * @param obfuscated {@code true} when the live jar renames members, which is
     *                   the only case a table is needed for
     * @return every table worth trying, most specific first; empty when the
     *         runtime needs none
     */
    static List<Candidate> candidates(boolean obfuscated) {
        List<Candidate> out = new ArrayList<>();
        if (!obfuscated) return out;

        String override = System.getProperty(OVERRIDE_PROP);
        if (override != null && !override.trim().isEmpty()) {
            File f = new File(override.trim());
            if (f.isFile()) {
                LOGGER.info("Using mapping override {}", f.getAbsolutePath());
                out.add(new Candidate(f.getAbsolutePath(), true));
            } else {
                LOGGER.warn("-D{}={} does not exist; ignoring override", OVERRIDE_PROP, override);
            }
        }

        for (String rel : versionedEntries(version())) {
            if (exists(rel)) out.add(new Candidate(rel, false));
        }
        for (String rel : new String[]{"mapping.srg", "client_mappings.txt"}) {
            if (exists(rel)) out.add(new Candidate(rel, false));
        }
        if (out.isEmpty()) {
            LOGGER.warn("No mapping table found for version {} (checked mappings/{}), classpath "
                    + "and svc.resources", version(), version());
        }
        return out;
    }

    /** Opens the first candidate, used when validation is not wanted. */
    static InputStream openFirst(boolean obfuscated) {
        List<Candidate> all = candidates(obfuscated);
        if (all.isEmpty()) return null;
        return all.get(0).open();
    }

    /**
     * @return the bundle entries for a version, in preference order. The
     *         ProGuard export leads because a vanilla jar is the case that needs
     *         a table most often; a Forge install carries only the {@code .srg},
     *         so the order costs it nothing.
     */
    private static String[] versionedEntries(String v) {
        return new String[]{
                "mappings/" + v + "/client_mappings.txt",
                "mappings/" + v + "/mapping.srg",
                // Fabric runs on intermediary names, so a tiny table is the only
                // one of the three that describes its runtime. It is listed last
                // because it is the largest file by an order of magnitude and the
                // other two are preferred when a version has both.
                "mappings/" + v + "/mappings.tiny",
        };
    }

    /**
     * Lists the mapping candidates shipped for one <i>specific</i> version,
     * independent of the version the running game reports.
     *
     * <p>{@link #candidates(boolean)} is keyed to the live jar, which is wrong
     * for the Fabric intermediary chain: there the payload was compiled against
     * the baseline ({@code 1.20.1}) names, so the ProGuard export and the tiny
     * table must come from <i>that same baseline</i> — not from the version the
     * game happens to be. {@link PayloadRemap} uses this to anchor the
     * {@code readable -> intermediary} composition to the baseline, which is
     * exactly the "anchor once" route that survives a game-version jump.
     *
     * @param v         the version whose bundle entries to list (e.g.
     *                  {@code "1.20.1"})
     * @param obfuscated {@code true} when the payload side renames members
     * @return every baseline table worth trying, most specific first; the same
     *         shape and resource plumbing as {@link #candidates(boolean)}
     */
    static List<Candidate> candidatesForVersion(String v, boolean obfuscated) {
        List<Candidate> out = new ArrayList<>();
        if (!obfuscated) return out;
        for (String rel : versionedEntries(v)) {
            if (exists(rel)) out.add(new Candidate(rel, false));
        }
        // The baseline's {@code mapping.srg} still lives at the resource root in
        // this tree (it is the Forge release table, not a per-version bundle
        // entry), so it must be reachable through the same fallback the live
        // path uses. Without it an SRG payload cannot recover its readable names.
        for (String rel : new String[]{"mapping.srg", "client_mappings.txt"}) {
            if (exists(rel)) out.add(new Candidate(rel, false));
        }
        if (out.isEmpty()) {
            LOGGER.warn("No mapping table found for version {} (checked mappings/{})", v, v);
        }
        return out;
    }

    /** @return the running game version, e.g. {@code 1.20.1}. */
    static String version() {
        String v = version;
        if (v != null) return v;

        v = System.getProperty("sin30.mc.version");
        if (isBlank(v)) v = readVersionJson();
        if (isBlank(v)) {
            LOGGER.warn("Could not determine the game version; falling back to {}", VersionFallback.VERSION);
            v = VersionFallback.VERSION;
        }
        version = v;
        LOGGER.info("Detected game version {}", v);
        return v;
    }

    // ------------------------------------------------------------------
    // resource plumbing
    // ------------------------------------------------------------------

    private static boolean exists(String relative) {
        try (InputStream is = openResource(relative)) {
            return is != null;
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * Opens a resource by relative name, from the classpath and then from the
     * extracted resource directory.
     *
     * <p>Both spellings of each location are tried with and without a leading
     * slash: {@code Class#getResourceAsStream} treats them differently (absolute
     * vs relative to this class's package), and a jar repackaged by an
     * obfuscator's plugin is not guaranteed to preserve either.
     */
    private static InputStream openResource(String relative) {
        Set<String> tried = new LinkedHashSet<>();
        tried.add("/" + relative);
        tried.add(relative);
        for (String name : tried) {
            InputStream cp = MappingBundle.class.getResourceAsStream(name);
            if (cp != null) return cp;
        }
        String dir = System.getProperty("svc.resources");
        if (dir == null) return null;
        return openFile(new File(dir, relative));
    }

    private static InputStream openFile(File f) {
        if (!f.isFile()) return null;
        try {
            return new FileInputStream(f);
        } catch (Exception ignored) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // version detection
    // ------------------------------------------------------------------

    /**
     * Reads {@code version.json}, which every Minecraft jar carries at its root
     * and whose {@code id} field is the release name ({@code "1.20.1"}).
     *
     * <p>Parsed by scanning for the field rather than with a JSON library: the
     * file is small, has a fixed shape, and this code runs before the platform
     * has necessarily made a JSON implementation visible.
     *
     * @return the version id, or {@code null} when the file is unavailable
     */
    private static String readVersionJson() {
        InputStream is = openResource("version.json");
        if (is == null) return null;
        try (InputStream in = is) {
            String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            return extractId(json);
        } catch (Throwable t) {
            LOGGER.warn("Could not read version.json: {}", t.toString());
            return null;
        }
    }

    /**
     * Extracts the first {@code "id"} string literal.
     *
     * <p>{@code id} is preferred over {@code name} because the two differ on
     * snapshots and pre-releases, and only {@code id} is the filename-safe token
     * a bundle directory can be keyed on.
     */
    static String extractId(String json) {
        if (json == null || json.isEmpty()) return null;
        int at = json.indexOf("\"id\"");
        if (at < 0) return null;
        int colon = json.indexOf(':', at + 4);
        if (colon < 0) return null;
        int open = json.indexOf('"', colon + 1);
        if (open < 0) return null;
        int close = json.indexOf('"', open + 1);
        if (close < 0) return null;
        String id = json.substring(open + 1, close).trim();
        return id.isEmpty() ? null : id;
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    /**
     * Last-resort version constant used only when {@code version.json} cannot be
     * read at all, which happens when the payload is attached to a host that
     * suppressed the jar's resources.
     */
    static final class VersionFallback {
        /**
         * The version whose mapping bundle is guaranteed to be present, so a
         * failed probe degrades to the tree's baseline instead of disabling
         * remapping.
         */
        static final String VERSION = "1.20.1";

        private VersionFallback() {
        }
    }
}
