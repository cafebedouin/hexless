// JvmMap: extract the reader-flow graph of a JVM library from its bytecode.
//
// For every method that handles a parse reader (a scorex Reader subtype: CoreByteReader,
// SigmaByteReader, ...), it records, with the source line of each:
//   CALL       calls and lambdas that receive a reader, or that go to a method which
//              creates its own reader, and WHICH reader they receive: "same" (this
//              method's own reader parameter, or `this` inside a reader class), "new"
//              (a reader this method created), or "other" (a field, a call result)
//   STATE      reads and writes of reader state (valDefTypeStore, constantStore, level,
//              positionLimit, ...) and of the VersionContext
//   NEWREADER  places that create a reader
// Which reader a value is comes from ASM's data-flow analysis (SourceInterpreter): each
// argument is traced back through locals, casts and DUPs to where it came from. Virtual
// and interface calls are resolved by class hierarchy analysis: every override in a
// subclass is a possible target.
//
// Usage (run by build.sh):
//   java -cp <asm, asm-tree, asm-analysis jars> JvmMap.java <out-dir> <analyzed.jar> [<hierarchy.jar>...]
// The first jar is analyzed; the others only complete the class hierarchy.
// Output: <out-dir>/methods.tsv, <out-dir>/events.tsv (formats in the README).

package sigma.hexless.map;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;
import org.objectweb.asm.*;
import org.objectweb.asm.tree.*;
import org.objectweb.asm.tree.analysis.*;

public class JvmMap {
    static final String READER_ROOT = "scorex/util/serialization/Reader";
    // Calls that hand back a fresh reader.
    static final Set<String> NEW_READER_CALLS = Set.of("startReader", "newReader");
    // Reader methods that parse a structure (and so are graph edges), unlike byte reads.
    static final Set<String> PARSING_READER_CALLS =
            Set.of("getValue", "getValues", "getType", "getOption", "newReader", "mark");
    // Reader members that are state, not byte reads. Name -> state label.
    static final Map<String, String> STATE = new LinkedHashMap<>();
    static {
        STATE.put("valDefTypeStore", "valDefTypeStore");
        STATE.put("constantStore", "constantStore");
        STATE.put("constantStore_$eq", "constantStore");
        STATE.put("resolvePlaceholdersToConstants", "resolvePlaceholdersToConstants");
        STATE.put("resolvePlaceholdersToConstants_$eq", "resolvePlaceholdersToConstants");
        STATE.put("level", "level");
        STATE.put("level_$eq", "level");
        STATE.put("positionLimit", "positionLimit");
        STATE.put("positionLimit_$eq", "positionLimit");
        STATE.put("wasDeserialize", "wasDeserialize");
        STATE.put("wasDeserialize_$eq", "wasDeserialize");
        STATE.put("wasUsingBlockchainContext", "wasUsingBlockchainContext");
        STATE.put("wasUsingBlockchainContext_$eq", "wasUsingBlockchainContext");
        STATE.put("position_$eq", "position (seek)");
        STATE.put("mark", "mark");
        STATE.put("maxTreeDepth", "maxTreeDepth");
    }

    static final Map<String, ClassNode> classes = new HashMap<>();     // all jars
    static final Set<String> analyzed = new HashSet<>();               // first jar only
    static final Map<String, Set<String>> subtypes = new HashMap<>();  // direct subtypes
    static final Map<String, Boolean> readerCache = new HashMap<>();

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("usage: JvmMap <out-dir> <analyzed.jar> [<hierarchy.jar>...]");
            System.exit(2);
        }
        Path out = Paths.get(args[0]);
        Files.createDirectories(out);
        for (int i = 1; i < args.length; i++) loadJar(args[i], i == 1);
        for (ClassNode c : classes.values()) {
            if (c.superName != null) subtypes.computeIfAbsent(c.superName, k -> new TreeSet<>()).add(c.name);
            for (String itf : c.interfaces) subtypes.computeIfAbsent(itf, k -> new TreeSet<>()).add(c.name);
        }

        // Pass 1: which methods create a reader themselves.
        Map<String, Integer> createsReader = new HashMap<>();
        for (String cn : new TreeSet<>(analyzed)) {
            for (MethodNode m : classes.get(cn).methods) {
                int line = 0;
                for (AbstractInsnNode in : m.instructions) {
                    if (in instanceof LineNumberNode) line = ((LineNumberNode) in).line;
                    if (createsReaderInsn(in)) { createsReader.putIfAbsent(id(cn, m), line); }
                }
            }
        }

        StringWriter events = new StringWriter();
        try (PrintWriter ew = new PrintWriter(events)) {
            ew.println("caller\tline\tkind\ttarget\treader\tdetail");
            int failed = 0;
            for (String cn : new TreeSet<>(analyzed)) {
                ClassNode c = classes.get(cn);
                boolean readerClass = isReader(cn);
                for (MethodNode m : c.methods) {
                    List<Integer> rslots = readerSlots(cn, m, readerClass);
                    String mid = id(cn, m);
                    boolean relevant = !rslots.isEmpty() || createsReader.containsKey(mid);
                    if ((m.access & (Opcodes.ACC_ABSTRACT | Opcodes.ACC_NATIVE)) != 0) continue;
                    if (!relevant && !callsReaderCreator(m, createsReader)) continue;
                    try {
                        analyzeMethod(cn, m, rslots, createsReader, ew);
                    } catch (AnalyzerException e) {
                        failed++;
                        ew.println(String.join("\t", mid, "0", "ERROR", "", "", clean(e.getMessage())));
                    }
                }
            }
            if (failed > 0) System.err.println("jvmmap: " + failed + " methods could not be analyzed (ERROR rows)");
        }
        Files.writeString(out.resolve("events.tsv"), events.toString(), StandardCharsets.UTF_8);

        // methods.tsv: only the methods the events mention (callers and targets).
        Set<String> mentioned = new HashSet<>();
        for (String row : events.toString().split("\n")) {
            String[] f = row.split("\t", -1);
            if (f.length < 4 || f[0].equals("caller")) continue;
            mentioned.add(f[0]);
            if (f[2].equals("CALL") || f[2].equals("DISPATCH") || f[2].equals("LAMBDA"))
                mentioned.addAll(Arrays.asList(f[3].split(",")));
        }
        try (PrintWriter mw = writer(out.resolve("methods.tsv"))) {
            mw.println("id\tclass\tmethod\tdesc\tsource\tline_first\tline_last\tflags\treader_params\tcreates_reader_line");
            for (String cn : new TreeSet<>(classes.keySet())) {
                ClassNode c = classes.get(cn);
                for (MethodNode m : c.methods) {
                    String mid = id(cn, m);
                    if (!mentioned.contains(mid)) continue;
                    int[] lines = lineRange(m);
                    mw.println(String.join("\t", mid, cn, m.name, m.desc, src(c),
                            String.valueOf(lines[0]), String.valueOf(lines[1]), flags(m),
                            readerSlots(cn, m, isReader(cn)).toString().replace(" ", ""),
                            createsReader.containsKey(mid) ? String.valueOf(createsReader.get(mid)) : ""));
                }
            }
        }
    }

    static void analyzeMethod(String cn, MethodNode m, List<Integer> rslots,
                              Map<String, Integer> createsReader, PrintWriter ew) throws AnalyzerException {
        Analyzer<SourceValue> an = new Analyzer<>(new SourceInterpreter());
        Frame<SourceValue>[] frames = an.analyze(cn, m);
        String mid = id(cn, m);
        Origin origin = new Origin(m, frames, rslots);
        int line = 0;
        AbstractInsnNode[] insns = m.instructions.toArray();
        for (int i = 0; i < insns.length; i++) {
            AbstractInsnNode in = insns[i];
            if (in instanceof LineNumberNode) { line = ((LineNumberNode) in).line; continue; }
            Frame<SourceValue> f = frames[i];
            if (f == null) continue; // unreachable code
            if (createsReaderInsn(in)) {
                ew.println(String.join("\t", mid, String.valueOf(line), "NEWREADER", insnTarget(in), "", ""));
            }
            if (in instanceof MethodInsnNode) {
                MethodInsnNode mi = (MethodInsnNode) in;
                Type[] at = Type.getArgumentTypes(mi.desc);
                boolean hasRecv = mi.getOpcode() != Opcodes.INVOKESTATIC;
                int nvals = at.length + (hasRecv ? 1 : 0);
                int base = f.getStackSize() - nvals;
                // Which reader each reader-typed value (receiver included) is.
                Set<String> readers = new TreeSet<>();
                if (hasRecv && isReader(mi.owner)) readers.addAll(origin.of(f.getStack(base)));
                for (int a = 0; a < at.length; a++) {
                    if (at[a].getSort() == Type.OBJECT && isReader(at[a].getInternalName()))
                        readers.addAll(origin.of(f.getStack(base + (hasRecv ? 1 : 0) + a)));
                }
                String calleeId = mi.owner + "." + mi.name + mi.desc;
                // State access: reader members, the stores' methods, VersionContext.
                if (hasRecv && isReader(mi.owner) && STATE.containsKey(mi.name)) {
                    String op = mi.name.endsWith("_$eq") ? "write" : "read";
                    ew.println(String.join("\t", mid, String.valueOf(line), "STATE",
                            STATE.get(mi.name), join(readers), op));
                    continue;
                }
                // Plain byte reads on the reader (getByte, getUInt, ...): one READ row, no graph edge.
                if (hasRecv && isReader(mi.owner) && !PARSING_READER_CALLS.contains(mi.name)) {
                    ew.println(String.join("\t", mid, String.valueOf(line), "READ", mi.name, join(readers), ""));
                    continue;
                }
                if (mi.owner.equals("sigma/serialization/ValDefTypeStore")
                        || mi.owner.equals("sigma/serialization/ConstantStore")) {
                    String store = mi.owner.endsWith("ValDefTypeStore") ? "valDefTypeStore" : "constantStore";
                    ew.println(String.join("\t", mid, String.valueOf(line), "STATE", store, "",
                            mi.name.equals("<init>") ? "create" : mi.name));
                } else if (mi.owner.startsWith("sigma/VersionContext")) {
                    ew.println(String.join("\t", mid, String.valueOf(line), "STATE", "VersionContext", "", mi.name));
                }
                // Calls that carry a reader, or reach a method that makes its own reader.
                List<String> targets = resolve(mi);
                boolean toCreator = false;
                for (String t : targets) if (createsReader.containsKey(t)) toCreator = true;
                if (!readers.isEmpty() || toCreator) {
                    String kind = (mi.getOpcode() == Opcodes.INVOKEVIRTUAL || mi.getOpcode() == Opcodes.INVOKEINTERFACE)
                            && targets.size() > 1 ? "DISPATCH" : "CALL";
                    ew.println(String.join("\t", mid, String.valueOf(line), kind, String.join(",", targets),
                            readers.isEmpty() ? "none" : join(readers), calleeId));
                }
            } else if (in instanceof InvokeDynamicInsnNode) {
                InvokeDynamicInsnNode indy = (InvokeDynamicInsnNode) in;
                if (indy.bsmArgs.length < 2 || !(indy.bsmArgs[1] instanceof Handle)) continue;
                Handle h = (Handle) indy.bsmArgs[1];
                Type[] cap = Type.getArgumentTypes(indy.desc);
                int base = f.getStackSize() - cap.length;
                Set<String> readers = new TreeSet<>();
                for (int a = 0; a < cap.length; a++) {
                    if (cap[a].getSort() == Type.OBJECT && isReader(cap[a].getInternalName()))
                        readers.addAll(origin.of(f.getStack(base + a)));
                }
                String target = h.getOwner() + "." + h.getName() + h.getDesc();
                if (!readers.isEmpty() || createsReader.containsKey(target)) {
                    ew.println(String.join("\t", mid, String.valueOf(line), "LAMBDA", target,
                            readers.isEmpty() ? "none" : join(readers), "captured by " + indy.name));
                }
            }
        }
    }

    /** Traces a stack value back to where the reader came from. */
    static final class Origin {
        final MethodNode m;
        final Frame<SourceValue>[] frames;
        final List<Integer> rslots;
        final Map<AbstractInsnNode, Set<String>> memo = new HashMap<>();
        Origin(MethodNode m, Frame<SourceValue>[] frames, List<Integer> rslots) {
            this.m = m; this.frames = frames; this.rslots = rslots;
        }
        Set<String> of(SourceValue v) {
            Set<String> r = new TreeSet<>();
            for (AbstractInsnNode in : v.insns) r.addAll(ofInsn(in));
            if (r.isEmpty()) r.add("other:unknown");
            return r;
        }
        Set<String> ofInsn(AbstractInsnNode in) {
            Set<String> cached = memo.get(in);
            if (cached != null) return cached;
            memo.put(in, Set.of("other:cycle"));
            Set<String> r = new TreeSet<>();
            int idx = m.instructions.indexOf(in);
            Frame<SourceValue> f = frames[idx];
            int op = in.getOpcode();
            if (op == Opcodes.ALOAD) {
                int slot = ((VarInsnNode) in).var;
                SourceValue local = f.getLocal(slot);
                if (local.insns.isEmpty()) {
                    r.add(rslots.contains(slot) ? "same" : "other:param" + slot);
                } else {
                    for (AbstractInsnNode st : local.insns) {
                        Frame<SourceValue> sf = frames[m.instructions.indexOf(st)];
                        if (st.getOpcode() == Opcodes.ASTORE && sf != null)
                            r.addAll(of(sf.getStack(sf.getStackSize() - 1)));
                        else r.add("other:local");
                    }
                }
            } else if (op == Opcodes.CHECKCAST || op == Opcodes.DUP || op == Opcodes.DUP_X1
                    || op == Opcodes.DUP_X2) {
                r.addAll(of(f.getStack(f.getStackSize() - 1)));
            } else if (op == Opcodes.NEW) {
                r.add(isReader(((TypeInsnNode) in).desc) ? "new" : "other:new");
            } else if (in instanceof MethodInsnNode) {
                MethodInsnNode mi = (MethodInsnNode) in;
                Type ret = Type.getReturnType(mi.desc);
                if (NEW_READER_CALLS.contains(mi.name)) r.add("new");
                else if (mi.name.equals("mark") && isReader(mi.owner)) {
                    // mark() returns the reader itself
                    int nvals = Type.getArgumentTypes(mi.desc).length + 1;
                    r.addAll(of(f.getStack(f.getStackSize() - nvals)));
                } else r.add("other:call " + simple(mi.owner) + "." + mi.name
                        + (ret.getSort() == Type.OBJECT && isReader(ret.getInternalName()) ? "" : "?"));
            } else if (in instanceof FieldInsnNode) {
                FieldInsnNode fi = (FieldInsnNode) in;
                r.add("other:field " + simple(fi.owner) + "." + fi.name);
            } else if (op == Opcodes.ACONST_NULL) {
                r.add("other:null");
            } else {
                r.add("other:op" + op);
            }
            memo.put(in, r);
            return r;
        }
    }

    /** Possible targets of a call: the resolved declaration plus overrides in subtypes. */
    static List<String> resolve(MethodInsnNode mi) {
        Set<String> out = new LinkedHashSet<>();
        String up = resolveUp(mi.owner, mi.name, mi.desc);
        if (up != null) out.add(up);
        if (mi.getOpcode() == Opcodes.INVOKEVIRTUAL || mi.getOpcode() == Opcodes.INVOKEINTERFACE) {
            Deque<String> todo = new ArrayDeque<>(subtypes.getOrDefault(mi.owner, Set.of()));
            Set<String> seen = new HashSet<>();
            while (!todo.isEmpty()) {
                String s = todo.pop();
                if (!seen.add(s)) continue;
                ClassNode c = classes.get(s);
                if (c != null) for (MethodNode m : c.methods)
                    if (m.name.equals(mi.name) && m.desc.equals(mi.desc)
                            && (m.access & Opcodes.ACC_ABSTRACT) == 0) out.add(id(s, m));
                todo.addAll(subtypes.getOrDefault(s, Set.of()));
            }
        }
        if (out.isEmpty()) out.add(mi.owner + "." + mi.name + mi.desc);
        return new ArrayList<>(out);
    }

    static String resolveUp(String owner, String name, String desc) {
        Deque<String> todo = new ArrayDeque<>(List.of(owner));
        Set<String> seen = new HashSet<>();
        while (!todo.isEmpty()) {
            String cn = todo.pop();
            if (!seen.add(cn)) continue;
            ClassNode c = classes.get(cn);
            if (c == null) continue;
            for (MethodNode m : c.methods)
                if (m.name.equals(name) && m.desc.equals(desc) && (m.access & Opcodes.ACC_ABSTRACT) == 0)
                    return id(cn, m);
            if (c.superName != null) todo.add(c.superName);
            todo.addAll(c.interfaces);
        }
        return null;
    }

    static boolean isReader(String internalName) {
        Boolean b = readerCache.get(internalName);
        if (b != null) return b;
        readerCache.put(internalName, false);
        boolean r = internalName.equals(READER_ROOT);
        ClassNode c = classes.get(internalName);
        if (!r && c != null) {
            if (c.superName != null && isReader(c.superName)) r = true;
            for (String i : c.interfaces) if (isReader(i)) r = true;
        }
        readerCache.put(internalName, r);
        return r;
    }

    static List<Integer> readerSlots(String cn, MethodNode m, boolean readerClass) {
        List<Integer> slots = new ArrayList<>();
        int slot = 0;
        if ((m.access & Opcodes.ACC_STATIC) == 0) {
            if (readerClass) slots.add(0);
            slot = 1;
        }
        for (Type t : Type.getArgumentTypes(m.desc)) {
            if (t.getSort() == Type.OBJECT && isReader(t.getInternalName())) slots.add(slot);
            slot += t.getSize();
        }
        return slots;
    }

    static boolean createsReaderInsn(AbstractInsnNode in) {
        if (in.getOpcode() == Opcodes.NEW) return isReader(((TypeInsnNode) in).desc);
        if (in instanceof MethodInsnNode) return NEW_READER_CALLS.contains(((MethodInsnNode) in).name);
        return false;
    }

    static boolean callsReaderCreator(MethodNode m, Map<String, Integer> createsReader) {
        for (AbstractInsnNode in : m.instructions) {
            if (in instanceof MethodInsnNode) {
                for (String t : resolve((MethodInsnNode) in)) if (createsReader.containsKey(t)) return true;
            } else if (in instanceof InvokeDynamicInsnNode) {
                InvokeDynamicInsnNode indy = (InvokeDynamicInsnNode) in;
                if (indy.bsmArgs.length > 1 && indy.bsmArgs[1] instanceof Handle) {
                    Handle h = (Handle) indy.bsmArgs[1];
                    if (createsReader.containsKey(h.getOwner() + "." + h.getName() + h.getDesc())) return true;
                }
            }
        }
        return false;
    }

    static String insnTarget(AbstractInsnNode in) {
        if (in instanceof TypeInsnNode) return "new " + ((TypeInsnNode) in).desc;
        MethodInsnNode mi = (MethodInsnNode) in;
        return mi.owner + "." + mi.name + mi.desc;
    }

    static void loadJar(String path, boolean analyze) throws IOException {
        try (ZipFile z = new ZipFile(path)) {
            for (Enumeration<? extends ZipEntry> e = z.entries(); e.hasMoreElements(); ) {
                ZipEntry ze = e.nextElement();
                if (!ze.getName().endsWith(".class") || ze.getName().startsWith("META-INF/")) continue;
                try (InputStream is = z.getInputStream(ze)) {
                    ClassNode c = new ClassNode();
                    new ClassReader(is).accept(c, 0);
                    if (classes.putIfAbsent(c.name, c) == null && analyze) analyzed.add(c.name);
                }
            }
        }
    }

    static int[] lineRange(MethodNode m) {
        int lo = 0, hi = 0;
        for (AbstractInsnNode in : m.instructions) {
            if (in instanceof LineNumberNode) {
                int l = ((LineNumberNode) in).line;
                if (lo == 0 || l < lo) lo = l;
                if (l > hi) hi = l;
            }
        }
        return new int[]{lo, hi};
    }

    static String id(String cn, MethodNode m) { return cn + "." + m.name + m.desc; }
    static String src(ClassNode c) {
        String pkg = c.name.contains("/") ? c.name.substring(0, c.name.lastIndexOf('/') + 1) : "";
        return c.sourceFile == null ? "" : pkg + c.sourceFile;
    }
    static String flags(MethodNode m) {
        List<String> f = new ArrayList<>();
        if ((m.access & Opcodes.ACC_BRIDGE) != 0) f.add("bridge");
        if ((m.access & Opcodes.ACC_SYNTHETIC) != 0) f.add("synthetic");
        if ((m.access & Opcodes.ACC_STATIC) != 0) f.add("static");
        if ((m.access & Opcodes.ACC_ABSTRACT) != 0) f.add("abstract");
        return String.join(",", f);
    }
    static String simple(String internalName) { return internalName.substring(internalName.lastIndexOf('/') + 1); }
    static String join(Set<String> s) { return String.join("|", s); }
    static String clean(String s) { return s == null ? "" : s.replace('\t', ' ').replace('\n', ' '); }
    static PrintWriter writer(Path p) throws IOException {
        return new PrintWriter(Files.newBufferedWriter(p, StandardCharsets.UTF_8));
    }
}
