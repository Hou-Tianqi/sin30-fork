package client.sin30.asm;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * Name-translation tables, populated from one of the mapping file formats the
 * game ships in.
 *
 * <p>Three formats are supported because Minecraft exposes three very different
 * naming schemes depending on how it is launched:
 *
 * <ul>
 *   <li><b>{@code mapping.srg}</b> — Forge release jars. Lines look like
 *       {@code MD: a/b/C m_123_ (I)V net/minecraft/src/D func_456_ (I)V}.</li>
 *   <li><b>{@code client_mappings.txt}</b> — Mojang's ProGuard export, shipped
 *       alongside every version's json. This is what a <i>vanilla</i> runtime
 *       needs, because there the live jar carries ProGuard names ({@code s},
 *       {@code b}) rather than SRG ones.</li>
 *   <li><b>intermediary {@code mappings.tiny}</b> — Fabric. The live jar keeps
 *       stable intermediate names ({@code class_310}, {@code method_1551}) that
 *       are neither mojmap nor ProGuard, and that survive mod recompilation
 *       across game versions.</li>
 * </ul>
 *
 * <p>Both are normalised into the same lookup shape: keys are the
 * <b>source</b> (readable) names the mod is compiled against, values are the
 * runtime names. Callers therefore never care which file the data came from.
 *
 * <h2>Why the keys carry descriptors</h2>
 *
 * <p>ProGuard assigns names from a single per-class namespace, so a field and a
 * method can both end up as {@code b}. In 1.20.1 {@code Minecraft} alone has 22
 * distinct members named {@code b}, including the field {@code DEFAULT_FONT} and
 * the method {@code countryEqualsISO3}. Keying fields and methods by bare name
 * would collapse them into one another and silently rename a field read into a
 * method call, so methods are keyed by {@code owner/name+descriptor} and fields
 * by {@code owner/name} in a separate table.
 */
final class MappingData {

    /** {@code owner/name+desc} -> runtime method name. */
    final Map<String, String> methods = new HashMap<>();

    /** {@code owner/name} -> runtime field name. */
    final Map<String, String> fields = new HashMap<>();

    /**
     * Source class internal name -> runtime class internal name.
     *
     * <p>A vanilla release jar renames classes as well as members: on 1.20.1
     * {@code net/minecraft/client/Minecraft} is {@code enn}. Forge release jars
     * do not (every {@code CL:} line in {@code mapping.srg} is identity), which
     * is why this table stayed unnecessary until the payload had to serve a
     * vanilla runtime.
     *
     * <p>Two things depend on it: the patch index has to be keyed by the
     * <i>runtime</i> name so a transformed class can be found, and every
     * descriptor compared against live bytecode has to have its {@code L...;}
     * entries translated.
     */
    final Map<String, String> classes = new HashMap<>();

    /**
     * Fallback tables keyed without the owner, for patches that name a subclass
     * where the member is declared on a superclass.
     */
    final Map<String, String> methodFallback = new HashMap<>();
    final Map<String, String> fieldFallback = new HashMap<>();

    /**
     * Sentinel recorded when the same source name maps to different runtime
     * names in different classes, which makes a bare-name fallback unsafe.
     */
    static final String AMBIGUOUS = "\u0000sin30/ambiguous\u0000";

    int size() {
        return methods.size() + fields.size();
    }

    /** @return {@code true} when this table renames classes, not just members. */
    boolean remapsClasses() {
        return !classes.isEmpty();
    }

    /**
     * Translate a class internal name from source to runtime.
     *
     * @return the runtime name, or {@code sourceInternalName} when this table
     *         does not rename that class (which includes every class of a
     *         Forge release jar, where names are identity)
     */
    String remapClass(String sourceInternalName) {
        if (sourceInternalName == null || classes.isEmpty()) return sourceInternalName;
        String mapped = classes.get(sourceInternalName);
        return mapped != null ? mapped : sourceInternalName;
    }

    /**
     * Translate every class reference inside a JVM descriptor.
     *
     * <p>Descriptors are compared against live bytecode, and a live vanilla
     * descriptor is written in runtime names: the source desc
     * {@code (Lnet/minecraft/world/level/BlockGetter;ZZF)V} appears in the jar
     * as {@code (Lcls;ZZF)V}. Remapping only the method name therefore leaves
     * the comparison unmatched, so the handler is dropped even when its class
     * was reached.
     *
     * <p>Walks the {@code L...;} runs and translates the names between them;
     * primitives, arrays and generics-free signatures pass through untouched.
     * The descriptor is returned unchanged when the table has no class entries,
     * so a Forge runtime pays no allocation here.
     */
    String remapDescriptor(String sourceDesc) {
        if (sourceDesc == null || classes.isEmpty()) return sourceDesc;
        int firstObject = sourceDesc.indexOf('L');
        if (firstObject < 0) return sourceDesc;

        StringBuilder out = new StringBuilder(sourceDesc.length() + 16);
        int i = 0;
        while (i < sourceDesc.length()) {
            char c = sourceDesc.charAt(i);
            if (c != 'L') {
                out.append(c);
                i++;
                continue;
            }
            int semi = sourceDesc.indexOf(';', i);
            if (semi < 0) {
                // Malformed tail; keep the remainder verbatim rather than
                // guessing, so the caller sees exactly what it passed in.
                out.append(sourceDesc, i, sourceDesc.length());
                break;
            }
            String name = sourceDesc.substring(i + 1, semi);
            out.append('L').append(remapClass(name)).append(';');
            i = semi + 1;
        }
        return out.toString();
    }

    // ------------------------------------------------------------------
    // mapping.srg (Forge release jars)
    // ------------------------------------------------------------------

    /**
     * Parses {@code mapping.srg}.
     *
     * <p>Only {@code MD:} (method) and {@code FD:} (field) lines matter; the
     * file also carries {@code PK:}/{@code CL:} package and class entries that
     * this table never consults.
     *
     * <p>Method line shape: {@code MD: srgOwner/srgName srgDesc srcOwner/srcName srcDesc}
     * where the <i>source</i> side (tokens 3 and 4) is the readable name.
     */
    static MappingData fromSrg(InputStream in) throws IOException {
        MappingData data = new MappingData();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.length() < 4) continue;
                char kind = line.charAt(0);
                if (kind == 'C' && line.startsWith("CL:")) {
                    data.parseSrgClassLine(line);
                    continue;
                }
                if ((kind != 'M' && kind != 'F') || line.charAt(1) != 'D' || line.charAt(2) != ':') {
                    continue;
                }
                data.parseSrgLine(line);
            }
        }
        return data;
    }

    /**
     * {@code CL: runtimeOwner sourceOwner} — the runtime name comes first, the
     * readable name second, matching the {@code MD:} line layout.
     *
     * <p>Identity entries are dropped: a Forge release jar keeps every class
     * name, so recording 7,436 no-op entries would only make the table look
     * populated while {@link #remapsClasses()} stayed false for real.
     */
    private void parseSrgClassLine(String line) {
        String[] tok = line.split(" ");
        if (tok.length < 3) return;
        String runtimeName = tok[1];
        String sourceName = tok[2];
        if (runtimeName.isEmpty() || sourceName.isEmpty()) return;
        if (runtimeName.equals(sourceName)) return;
        classes.put(sourceName, runtimeName);
    }

    private void parseSrgLine(String line) {
        String[] tok = line.split(" ");
        if (line.charAt(0) == 'M') {
            if (tok.length < 5) return;
            String runtimeFull = tok[1];
            String sourceFull = tok[3];
            String sourceDesc = tok[4];
            String owner = ownerOf(sourceFull);
            String sourceName = simpleNameOf(sourceFull);
            String runtimeName = simpleNameOf(runtimeFull);
            if (owner == null || sourceName == null || runtimeName == null) return;
            if (sourceName.equals(runtimeName)) return;
            putMethod(owner, sourceName, sourceDesc, runtimeName);
        } else {
            if (tok.length < 3) return;
            String runtimeFull = tok[1];
            String sourceFull = tok[2];
            String owner = ownerOf(sourceFull);
            String sourceName = simpleNameOf(sourceFull);
            String runtimeName = simpleNameOf(runtimeFull);
            if (owner == null || sourceName == null || runtimeName == null) return;
            if (sourceName.equals(runtimeName)) return;
            putField(owner, sourceName, runtimeName);
        }
    }

    // ------------------------------------------------------------------
    // client_mappings.txt (Mojang ProGuard export; vanilla jars)
    // ------------------------------------------------------------------

    /**
     * Parses Mojang's ProGuard mapping export.
     *
     * <p>Shape:
     * <pre>
     * net.minecraft.client.Minecraft -&gt; enn:
     *     java.lang.String DEFAULT_FONT -&gt; b
     *     1840:1957:void tick() -&gt; s
     *     void setScreen(net.minecraft.client.gui.screens.Screen) -&gt; a
     * </pre>
     *
     * <p>Three details in that format are easy to get wrong and are handled
     * explicitly below:
     * <ol>
     *   <li>The method line leads with a {@code start:end:} bytecode range that
     *       must be stripped before reading the return type.</li>
     *   <li>The value before {@code ->} is {@code returnType name(args)}; the
     *       return type is <b>not</b> part of the descriptor. Reading only the
     *       parenthesised part would yield {@code ()} with no return type.</li>
     *   <li>The name still carries its {@code ()}, so it must be trimmed to the
     *       bare identifier.</li>
     * </ol>
     */
    static MappingData fromProguard(InputStream in) throws IOException {
        MappingData data = new MappingData();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String currentOwner = null;
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) continue;
                boolean indented = line.charAt(0) == ' ' || line.charAt(0) == '\t';
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;

                int arrow = trimmed.lastIndexOf(" -> ");
                if (arrow < 0) continue;
                String left = trimmed.substring(0, arrow).trim();
                String right = trimmed.substring(arrow + 4).trim();
                if (right.isEmpty()) continue;
                // Class lines end with ':' after the runtime name.
                boolean isClassLine = right.endsWith(":");

                if (isClassLine && !indented) {
                    currentOwner = left.replace('.', '/');
                    // Members are keyed by the SOURCE owner (that is what patch
                    // annotations name), but the class itself needs its runtime
                    // name recorded: on a vanilla jar the transformed class
                    // arrives as "enn", not "net/minecraft/client/Minecraft".
                    String runtimeClass = right.substring(0, right.length() - 1).trim();
                    if (!runtimeClass.isEmpty()) {
                        data.classes.put(currentOwner, runtimeClass.replace('.', '/'));
                    }
                    continue;
                }
                if (currentOwner == null) continue;

                if (left.indexOf('(') >= 0) {
                    data.putProguardMethod(currentOwner, left, right);
                } else {
                    data.putProguardField(currentOwner, left, right);
                }
            }
        }
        return data;
    }

    private void putProguardMethod(String owner, String signature, String runtimeName) {
        // Strip the leading "start:end:" bytecode range when present. The range
        // only appears on lines that carry it, so it is detected structurally
        // rather than assumed: "digits ':' digits ':'" at the very start.
        String body = stripBytecodeRange(signature);

        int paren = body.indexOf('(');
        if (paren <= 0) return;
        int close = body.indexOf(')', paren);
        if (close < 0) return;

        String declared = body.substring(0, paren).trim();   // "<returnType> <name>"
        int nameStart = declared.lastIndexOf(' ');
        if (nameStart <= 0) return;
        String returnType = declared.substring(0, nameStart).trim();
        String sourceName = declared.substring(nameStart + 1).trim();
        if (sourceName.isEmpty() || returnType.isEmpty()) return;

        String descriptor = "(" + parametersToDescriptor(body.substring(paren + 1, close))
                + ")" + typeToDescriptor(returnType);
        putMethod(owner, sourceName, descriptor, runtimeName);
    }

    /**
     * Converts a ProGuard parameter list into a JVM parameter descriptor.
     *
     * <p>ProGuard writes parameter types as <b>Java source names</b>
     * ({@code java.lang.String}, {@code net.minecraft.world.item.ItemStack[]}),
     * not as JVM descriptors, so each entry has to be translated. Copying the
     * parenthesised text verbatim — as an earlier version of this method did —
     * produces keys like {@code foo(java.lang.Object)V} that can never match a
     * real descriptor, silently disabling remapping for every method that takes
     * arguments.
     */
    private static String parametersToDescriptor(String params) {
        String trimmed = params.trim();
        if (trimmed.isEmpty()) return "";
        StringBuilder out = new StringBuilder();
        for (String part : trimmed.split(",")) {
            String type = part.trim();
            if (type.isEmpty()) continue;
            out.append(typeToDescriptor(type));
        }
        return out.toString();
    }

    /**
     * Removes a leading {@code start:end:} bytecode range, e.g. turning
     * {@code "703:704:void updateTitle()"} into {@code "void updateTitle()"}.
     *
     * <p>Lines without a range are returned unchanged, which is why this checks
     * for the exact {@code digits:digits:} shape instead of assuming a prefix
     * length.
     */
    private static String stripBytecodeRange(String signature) {
        int firstColon = signature.indexOf(':');
        if (firstColon <= 0 || !isAllDigits(signature, 0, firstColon)) return signature;
        int secondColon = signature.indexOf(':', firstColon + 1);
        if (secondColon <= firstColon + 1 || !isAllDigits(signature, firstColon + 1, secondColon)) {
            return signature;
        }
        return signature.substring(secondColon + 1).trim();
    }

    private static boolean isAllDigits(String s, int from, int to) {
        if (to <= from) return false;
        for (int i = from; i < to; i++) {
            if (!Character.isDigit(s.charAt(i))) return false;
        }
        return true;
    }

    private void putProguardField(String owner, String declaration, String runtimeName) {
        int nameStart = declaration.lastIndexOf(' ');
        if (nameStart <= 0) return;
        String sourceName = declaration.substring(nameStart + 1).trim();
        if (sourceName.isEmpty()) return;
        putField(owner, sourceName, runtimeName);
    }

    // ------------------------------------------------------------------
    // intermediary mappings.tiny (Fabric)
    // ------------------------------------------------------------------

    /**
     * Parses Fabric's intermediary {@code mappings.tiny} (format version 1).
     *
     * <p>Fabric does not run either naming scheme the other two parsers cover.
     * Its loader remaps the game jar to <b>intermediary</b> names — stable
     * synthetic identifiers such as {@code net/minecraft/class_310} and
     * {@code method_1551} — so that a mod compiled once keeps working across
     * game versions. Neither mojmap ({@code net/minecraft/client/Minecraft})
     * nor ProGuard ({@code gfj}) appears in a running Fabric jar.
     *
     * <p>Shape (tab separated, header {@code v1<TAB>official<TAB>intermediary}):
     * <pre>
     * v1	official	intermediary
     * CLASS	gfj	net/minecraft/class_310
     * FIELD	gfj	I	C	field_32145
     * METHOD	gfj	()V	a	method_1551
     * </pre>
     *
     * <p>Columns are {@code owner/descriptor/sourceName/runtimeName}, and the
     * descriptor is written in <b>official</b> types — that is what makes this
     * table composable with {@code client_mappings.txt}, which is keyed by the
     * same official names on its runtime side.
     *
     * <p>Note the direction: this parser's "source" side is the <i>official</i>
     * name, not a readable one, so the resulting table means
     * {@code official -> intermediary} and has to be joined through a ProGuard
     * table before it says anything about mojmap names.
     */
    static MappingData fromTiny(InputStream in) throws IOException {
        MappingData data = new MappingData();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(in, StandardCharsets.UTF_8), 1 << 16)) {
            String line;
            boolean headerSeen = false;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) continue;
                String[] tok = line.split("\t");
                if (!headerSeen) {
                    // The first line declares the format and namespaces. Anything
                    // else means this is not a tiny table at all, and returning an
                    // empty result makes the caller try its other candidates.
                    if (tok.length < 3 || !tok[0].startsWith("v1")) return new MappingData();
                    headerSeen = true;
                    continue;
                }
                switch (tok[0]) {
                    case "CLASS" -> {
                        if (tok.length < 3) break;
                        String official = tok[1];
                        String intermediary = tok[2];
                        if (official.isEmpty() || intermediary.isEmpty()) break;
                        if (official.equals(intermediary)) break;
                        data.classes.put(official, intermediary);
                    }
                    case "METHOD" -> {
                        if (tok.length < 5) break;
                        String owner = tok[1];
                        String desc = tok[2];
                        String officialName = tok[3];
                        String intermediaryName = tok[4];
                        if (owner.isEmpty() || desc.isEmpty()) break;
                        if (officialName.isEmpty() || intermediaryName.isEmpty()) break;
                        data.putMethod(owner, officialName, desc, intermediaryName);
                    }
                    case "FIELD" -> {
                        if (tok.length < 5) break;
                        String owner = tok[1];
                        String officialName = tok[3];
                        String intermediaryName = tok[4];
                        if (owner.isEmpty()) break;
                        if (officialName.isEmpty() || intermediaryName.isEmpty()) break;
                        data.putField(owner, officialName, intermediaryName);
                    }
                    default -> {
                        // Unknown tag: a newer tiny revision is free to add one and
                        // skipping it degrades gracefully.
                    }
                }
            }
        }
        return data;
    }

    /** Converts a Java source type name to a field descriptor. */
    private static String typeToDescriptor(String javaType) {
        StringBuilder arrays = new StringBuilder();
        String t = javaType;
        while (t.endsWith("[]")) {
            arrays.append('[');
            t = t.substring(0, t.length() - 2).trim();
        }
        String base;
        switch (t) {
            case "void":    base = "V"; break;
            case "boolean": base = "Z"; break;
            case "byte":    base = "B"; break;
            case "char":    base = "C"; break;
            case "short":   base = "S"; break;
            case "int":     base = "I"; break;
            case "long":    base = "J"; break;
            case "float":   base = "F"; break;
            case "double":  base = "D"; break;
            default:        base = "L" + t.replace('.', '/') + ";"; break;
        }
        return arrays + base;
    }

    // ------------------------------------------------------------------
    // shared bookkeeping
    // ------------------------------------------------------------------

    private void putMethod(String owner, String sourceName, String sourceDesc, String runtimeName) {
        if (sourceName.equals(runtimeName)) return;
        methods.put(owner + "/" + sourceName + sourceDesc, runtimeName);
        methodFallback.merge(sourceName + sourceDesc, runtimeName,
                (existing, fresh) -> existing.equals(fresh) ? existing : AMBIGUOUS);
    }

    private void putField(String owner, String sourceName, String runtimeName) {
        if (sourceName.equals(runtimeName)) return;
        fields.put(owner + "/" + sourceName, runtimeName);
        fieldFallback.merge(sourceName, runtimeName,
                (existing, fresh) -> existing.equals(fresh) ? existing : AMBIGUOUS);
    }

    private static String ownerOf(String internalName) {
        int slash = internalName.lastIndexOf('/');
        return slash <= 0 ? null : internalName.substring(0, slash);
    }

    private static String simpleNameOf(String internalName) {
        int slash = internalName.lastIndexOf('/');
        if (slash < 0) return null;
        String name = internalName.substring(slash + 1);
        return name.isEmpty() ? null : name;
    }
}
