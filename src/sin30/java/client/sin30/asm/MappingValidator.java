package client.sin30.asm;

import java.io.InputStream;
import java.util.Map;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Checks that a parsed mapping table actually describes the live game jar.
 *
 * <p>P1 made the mapping layer version-keyed, which introduced a new failure
 * mode: a bundle may contain <i>several</i> tables for one version (Forge's
 * {@code mapping.srg} and Mojang's {@code client_mappings.txt}) and they
 * describe two different naming schemes. Picking the wrong one is silent — the
 * tables simply never match, remapping degrades to pass-through, and the only
 * symptom is patch handlers that "target a method that does not exist".
 *
 * <p>So instead of trusting a file name or a build flag, each candidate table
 * is applied to a sample of real members on the live classes. The table that
 * resolves names wins.
 *
 * <h2>Why the class file is read instead of reflected over</h2>
 *
 * <p>The obvious implementation — {@code Class.forName} plus
 * {@code getDeclaredMethods()} — does not work here, and the way it fails is
 * silent. Reflecting over a game class forces its whole signature graph to
 * resolve: {@code getDeclaredMethods()} on {@code Minecraft} throws
 * {@link NoClassDefFoundError} for guava's {@code Stopwatch} unless every
 * library the jar links against is on the class path too. Bootstrap deliberately
 * runs with only the game jar and the payload visible, so most samples threw,
 * the throw was caught as "no such member", and a perfectly correct table scored
 * {@code 0.298} — below {@link #MIN_HIT_RATIO} — and got rejected.
 *
 * <p>Parsing the class bytes with ASM has no such coupling: the member table is
 * read straight out of the constant pool, nothing is resolved, and a missing
 * library cannot change the answer.
 *
 * <p>Members are matched by runtime name and parameter count rather than full
 * descriptor: a descriptor is written in <i>source</i> types, while the live
 * method's descriptor is written in whatever names that jar uses, so comparing
 * descriptors would compare two naming schemes and always fail. Name plus arity
 * is enough to separate SRG ({@code m_91383_}) from ProGuard ({@code s}) — the
 * two schemes share practically no method names — and it costs one class read
 * per sample entry.
 */
final class MappingValidator {

    /** How many entries of each kind are sampled; bounded because it reads classes. */
    private static final int SAMPLE = 24;

    /** Below this hit ratio a table is considered to describe a different jar. */
    private static final double MIN_HIT_RATIO = 0.5;

    private MappingValidator() {
    }

    /**
     * @return the fraction of sampled entries whose runtime name exists on the
     *         live class, in {@code [0, 1]}; {@code -1} when nothing could be
     *         sampled (which is treated as "unknown", not "invalid")
     */
    static double score(MappingData data) {
        ClassLoader loader = MappingValidator.class.getClassLoader();
        int attempted = 0;
        int tried = 0;
        int hits = 0;

        // Owners are named in *source* terms ("net/minecraft/client/Minecraft"),
        // but a vanilla jar only contains the obfuscated name ("enn"). Resolving
        // the source name directly loads nothing, every sample entry is skipped,
        // and score() collapses to -1 for every table — which accepts() reads as
        // "untested, keep it". That turned the validator into a no-op that could
        // never reject a wrong table.
        int methodsSeen = 0;
        for (Map.Entry<String, String> e : data.methods.entrySet()) {
            if (methodsSeen++ >= SAMPLE) break;
            String[] ownerAndName = splitOwnerAndSourceName(e.getKey());
            if (ownerAndName == null) continue;
            attempted++;
            MemberTable table = read(loader, data.remapClass(ownerAndName[0]));
            if (table == null) continue;
            tried++;
            if (table.hasMethod(e.getValue(), parameterCount(e.getKey()))) hits++;
        }

        int fieldsSeen = 0;
        for (Map.Entry<String, String> e : data.fields.entrySet()) {
            if (fieldsSeen++ >= SAMPLE) break;
            int slash = e.getKey().lastIndexOf('/');
            if (slash <= 0) continue;
            attempted++;
            MemberTable table = read(loader, data.remapClass(e.getKey().substring(0, slash)));
            if (table == null) continue;
            tried++;
            if (table.hasField(e.getValue())) hits++;
        }

        // "No owner could be resolved" and "owners resolved but no member matched"
        // are different answers and must not share -1. An identity table such as
        // Forge's mapping.srg on a vanilla jar resolves nothing at all (its CL:
        // lines keep the readable names, which do not exist in the release jar),
        // and reporting that as "untested" let it win by default over the table
        // that actually matched. Only a sample that resolved no owners *and* had
        // entries to try is unknown; one that resolved owners but matched nothing
        // scores a real zero.
        if (tried == 0) return attempted == 0 ? -1.0 : 0.0;
        return (double) hits / (double) tried;
    }

    /** @return {@code true} when the table describes the live jar convincingly. */
    static boolean accepts(MappingData data) {
        double s = score(data);
        return s < 0 || s >= MIN_HIT_RATIO;
    }

    // ------------------------------------------------------------------

    /** Declared member names of one class, keyed the way samples are compared. */
    private static final class MemberTable {

        private final java.util.Set<String> methods = new java.util.HashSet<>();
        private final java.util.Set<String> fields = new java.util.HashSet<>();

        boolean hasMethod(String name, int arity) {
            return arity >= 0 && name != null && methods.contains(name + '/' + arity);
        }

        boolean hasField(String name) {
            return name != null && fields.contains(name);
        }
    }

    /**
     * Reads one class's declared members from bytes.
     *
     * @return {@code null} when the class is not visible to the loader, which is
     *         the expected answer for an entry of a table that describes some
     *         other version — the caller counts it as untried, not as a miss
     */
    private static MemberTable read(ClassLoader loader, String internalName) {
        if (internalName == null) return null;
        // The loader that reaches the game jar is the payload's own loader, and
        // getResourceAsStream is the only lookup that works before the class is
        // defined. Absolute form is required: a relative resource name would be
        // resolved against this class's package.
        String resource = internalName + ".class";
        try (InputStream in = loader.getResourceAsStream(resource)) {
            if (in == null) return null;
            MemberTable table = new MemberTable();
            new ClassReader(in).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor,
                        String signature, String[] exceptions) {
                    // A static initialiser is not a patch target and its "<clinit>"
                    // name would never appear in a mapping table, so it is skipped
                    // rather than counted as a miss against every table.
                    if (!"<clinit>".equals(name)) {
                        table.methods.add(name + '/' + arityOf(descriptor));
                    }
                    return null;
                }

                @Override
                public FieldVisitor visitField(int access, String name, String descriptor,
                        String signature, Object value) {
                    table.fields.add(name);
                    return null;
                }
            }, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
            return table;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Counts parameters in a method descriptor such as {@code (IJLjava/lang/String;)V}. */
    private static int arityOf(String descriptor) {
        if (descriptor == null || descriptor.isEmpty() || descriptor.charAt(0) != '(') return -1;
        int count = 0;
        int i = 1;
        while (i < descriptor.length()) {
            char c = descriptor.charAt(i);
            if (c == ')') return count;
            if (c == 'L') {
                int semi = descriptor.indexOf(';', i);
                if (semi < 0) return -1;
                i = semi + 1;
                count++;
            } else if (c == '[') {
                // The element type follows and is counted with the array.
                i++;
            } else {
                i++;
                count++;
            }
        }
        return -1;
    }

    /**
     * Splits a {@code owner/sourceName+desc} method key into its owner and
     * source name, stopping at the descriptor.
     */
    private static String[] splitOwnerAndSourceName(String key) {
        // The owner boundary is the last slash *before* the descriptor. Using the
        // last slash in the whole key cuts inside the parameter list — a key like
        // "Gui/render(Lnet/minecraft/client/gui/GuiGraphics;F)V" would yield the
        // owner "Gui/render(Lnet/minecraft/client/gui", which loads nothing, so
        // every sampled entry was dropped and the score came out -1 for every
        // table. A -1 score is treated as "untested, accept", which turned the
        // validator into a no-op that could never reject a wrong table.
        int paren = key.indexOf('(');
        int boundary = paren < 0 ? key.length() : paren;
        int slash = key.lastIndexOf('/', boundary);
        if (slash <= 0) return null;
        String owner = key.substring(0, slash);
        int nameEnd = paren < 0 ? key.length() : paren;
        String name = key.substring(slash + 1, nameEnd);
        if (name.isEmpty()) return null;
        return new String[]{owner, name};
    }

    /** Counts parameters in the descriptor embedded in a method key. */
    private static int parameterCount(String key) {
        int paren = key.indexOf('(');
        if (paren < 0) return -1;
        return arityOf(key.substring(paren));
    }
}
