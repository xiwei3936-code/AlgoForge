import com.sun.jdi.AbsentInformationException;
import com.sun.jdi.ArrayReference;
import com.sun.jdi.ArrayType;
import com.sun.jdi.BooleanValue;
import com.sun.jdi.Bootstrap;
import com.sun.jdi.ByteValue;
import com.sun.jdi.CharValue;
import com.sun.jdi.ClassType;
import com.sun.jdi.DoubleValue;
import com.sun.jdi.Field;
import com.sun.jdi.FloatValue;
import com.sun.jdi.IntegerValue;
import com.sun.jdi.LocalVariable;
import com.sun.jdi.Location;
import com.sun.jdi.LongValue;
import com.sun.jdi.Method;
import com.sun.jdi.ObjectReference;
import com.sun.jdi.PrimitiveValue;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.ShortValue;
import com.sun.jdi.StackFrame;
import com.sun.jdi.StringReference;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.Value;
import com.sun.jdi.VirtualMachine;
import com.sun.jdi.VoidValue;
import com.sun.jdi.connect.Connector;
import com.sun.jdi.connect.ListeningConnector;
import com.sun.jdi.event.BreakpointEvent;
import com.sun.jdi.event.ClassPrepareEvent;
import com.sun.jdi.event.Event;
import com.sun.jdi.event.EventQueue;
import com.sun.jdi.event.EventSet;
import com.sun.jdi.event.ExceptionEvent;
import com.sun.jdi.event.MethodExitEvent;
import com.sun.jdi.event.VMDeathEvent;
import com.sun.jdi.event.VMDisconnectEvent;
import com.sun.jdi.request.BreakpointRequest;
import com.sun.jdi.request.ClassPrepareRequest;
import com.sun.jdi.request.EventRequest;
import com.sun.jdi.request.EventRequestManager;
import com.sun.jdi.request.ExceptionRequest;
import com.sun.jdi.request.MethodExitRequest;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Java 调试：录制 + 回放里「录制」的那一半（Python 那边是 src/debugTrace.js 里的 sys.settrace）。
 * =====================================================================================
 * 用 JDK 自带的调试接口（JDI，模块 jdk.jdi；被调的那个 JVM 要有 jdk.jdwp.agent）把判题外壳跑起来，
 * 学生代码每执行一行就停一下，记下行号、调用栈、局部变量、到这一步为止输出了多少字，然后继续。
 * 录完打印一行 JSON，格式和 Python 那边**完全一样**（见 debugTrace.js 文件头），界面上的回放一行不用分语言。
 *
 * 三个实测出来的决定（2026-11-17，开发机 JDK 21，改之前先读）：
 *   1. **不用单步（StepRequest），改成在学生代码的每一行下断点。**
 *      单步打开时 JVM 每执行一条字节码都要回调一次调试器，读一次对象要 3.5 毫秒；断点只在那一行停，0.37 毫秒。
 *      顺带的好处：从被调函数返回到调用者那一行的中间时不会多停一次（单步会），行号序列和 Python 一样。
 *   2. **不在被调的 JVM 里执行任何代码（不用 invokeMethod），对象内容由这边一个字段一个字段地读。**
 *      在那边调 toString 之类的辅助方法实测每秒只剩 250 步，而且一不小心就会执行到学生自己的代码，
 *      在断点上再停住 —— 调试器在等它返回，它在等调试器放行，当场卡死。直接读字段两边都没这个问题。
 *      代价是 HashMap / ArrayList 这些得认它们 JDK 里的字段名（table、elementData …），认不出的就只写类名。
 *   3. **只录 dbgEnter() 和 dbgExit() 之间。** 判题外壳在调用学生代码前后各调一次这两个空方法，这里在上面下断点。
 *      外壳转换输入、建链表、比较答案时也会碰到学生的类（比如学生自己定义了 ListNode），那些不录。
 *
 * 参数：输出目录 学生文件名 学生源文件路径 记录标记 输出标记 最多几步 最多几毫秒
 * 输出：先原样转发被调程序的标准输出（判题结果那几行），再换行 + 记录标记 + 一行 JSON。
 */
public class Hot100Debugger {

    static String outDir, userFile, traceMark, outMark;
    static int maxSteps;
    static long maxMs;
    static String[] srcLines = new String[0];

    static VirtualMachine vm;
    static Process proc;
    static EventRequestManager erm;
    static final Set<ReferenceType> userTypes = new HashSet<ReferenceType>();
    static ClassType judgeType;
    static Field outLenField;
    static Method enterM, exitM;
    static final List<EventRequest> recOnly = new ArrayList<EventRequest>();   // 只在录的时候开着的请求
    static final Set<Method> implicitCtors = new HashSet<Method>();           // 编译器补的默认构造函数：不停、也不记返回

    static boolean recording;
    static ThreadReference recThread;
    static long recStart;
    static String truncBy;                // null / "steps" / "time" / "size"

    /* 记录 */
    static final List<String> vals = new ArrayList<String>();
    static final Map<String, Integer> vidx = new HashMap<String, Integer>();
    static long valBytes;
    static final StringBuilder steps = new StringBuilder();
    static int nSteps;
    static final Map<String, Map<String, String>> types = new LinkedHashMap<String, Map<String, String>>();
    static final Map<Method, String> methodKey = new HashMap<Method, String>();

    /* 帧号：同一次调用在不同的步里要认得出是同一帧（界面靠它找「这一帧上一次停下时的变量」） */
    static int fidSeq;
    static final TreeMap<Integer, Object[]> shadow = new TreeMap<Integer, Object[]>();   // 深度 → {帧号, Method}
    static int base = -1;                 // 最外层学生帧下面还有几帧（判题外壳 + 反射）
    static int lastN;
    static final int WIN = 64;

    /* 去掉同一行的重复停顿。
       （异常往外传时不用像 Python 那边那样防「假返回」：JDI 在函数因异常退出时根本不发 MethodExit ——
         2026-11-17 实测，异常连穿 4 层、被接住和没被接住两种都是。scripts/test-debug-java.mjs 里有一条盯着。） */
    static int prevFid = -1, prevLine = -1;
    static long prevCode = -1;

    public static void main(String[] a) throws Exception {
        outDir = a[0]; userFile = a[1];
        try { srcLines = new String(Files.readAllBytes(Paths.get(a[2])), StandardCharsets.UTF_8).split("\r?\n", -1); }
        catch (Exception e) { /* 读不到源码只影响「跳过类声明那一行」 */ }
        traceMark = a[3]; outMark = a[4];
        maxSteps = Integer.parseInt(a[5]); maxMs = Long.parseLong(a[6]);

        PrintStream out = new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);
        try {
            launch();
            loop();
        } catch (com.sun.jdi.VMDisconnectedException e) {
            // 被调的程序结束了：正常收尾
        } catch (IllegalStateException e) {
            if (!String.valueOf(e.getMessage()).startsWith("NOJDWP")) throw e;
            System.err.println(e.getMessage());
            System.exit(5);
        } finally {
            if (proc != null) {
                if (truncBy != null || !proc.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) proc.destroyForcibly();
                proc.waitFor(3, java.util.concurrent.TimeUnit.SECONDS);
            }
            if (tOut != null) tOut.join(2000);
            if (tErr != null) tErr.join(2000);
        }

        // 被调程序的输出里拿出学生的输出那一行，其余（判题结果）原样转发
        String child = new String(childOut.toByteArray(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        StringBuilder rest = new StringBuilder();
        String studentOut = capturedOut;
        for (String line : child.split("\n", -1)) {
            if (studentOut == null && line.startsWith(outMark)) {
                studentOut = parseJsonString(line.substring(outMark.length()));
                continue;
            }
            rest.append(line).append('\n');
        }
        out.print(rest);
        StringBuilder sb = new StringBuilder();
        sb.append('\n').append(traceMark).append("{\"lang\":\"java\",\"vals\":[");
        for (int i = 0; i < vals.size(); i++) { if (i > 0) sb.append(','); sb.append(vals.get(i)); }
        sb.append("],\"steps\":[").append(steps).append("],\"types\":{");
        boolean first = true;
        for (Map.Entry<String, Map<String, String>> e : types.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append(js(e.getKey())).append(":{");
            boolean f2 = true;
            for (Map.Entry<String, String> v : e.getValue().entrySet()) {
                if (!f2) sb.append(',');
                f2 = false;
                sb.append(js(v.getKey())).append(':').append(js(v.getValue()));
            }
            sb.append('}');
        }
        sb.append("},\"out\":").append(js(studentOut == null ? "" : studentOut));
        sb.append(",\"trunc\":").append(truncBy != null);
        if (truncBy != null) sb.append(",\"truncBy\":").append(js(truncBy));
        sb.append(",\"max\":").append(maxSteps).append(",\"maxMs\":").append(maxMs).append("}\n");
        out.print(sb);
        out.flush();
        System.exit(0);
    }

    static final ByteArrayOutputStream childOut = new ByteArrayOutputStream();
    static Thread tOut, tErr;

    static Thread pump(final InputStream in, final OutputStream to) {
        Thread t = new Thread(new Runnable() {
            public void run() {
                byte[] buf = new byte[8192];
                try { for (int n; (n = in.read(buf)) > 0; ) { synchronized (to) { to.write(buf, 0, n); } } }
                catch (Exception e) { /* 进程没了 */ }
            }
        });
        t.setDaemon(true);
        t.start();
        return t;
    }

    /* ---------------- 起被调的 JVM ----------------
     * 不用 LaunchingConnector：它把命令行拼成一个字符串，路径里有空格（装在「AlgoForge v3.0.0」这种目录下）就会断开。
     * 这里自己开一个监听端，再用 ProcessBuilder（参数是数组，不经过命令行拼接）把被调的 JVM 起起来连过来。 */
    static void launch() throws Exception {
        ListeningConnector lc = null;
        for (ListeningConnector c : Bootstrap.virtualMachineManager().listeningConnectors()) {
            if (c.name().equals("com.sun.jdi.SharedMemoryListen")) { lc = c; break; }
        }
        String transport = "dt_shmem";
        Map<String, Connector.Argument> args;
        if (lc == null) {
            for (ListeningConnector c : Bootstrap.virtualMachineManager().listeningConnectors()) {
                if (c.name().equals("com.sun.jdi.SocketListen")) { lc = c; break; }
            }
            if (lc == null) throw new IllegalStateException("这个 Java 环境里没有可用的调试连接方式");
            transport = "dt_socket";
            args = lc.defaultArguments();
            args.get("localAddress").setValue("127.0.0.1");
            args.get("port").setValue("0");
        } else {
            args = lc.defaultArguments();
            args.get("name").setValue("hot100dbg-" + ProcessHandle.current().pid() + "-" + System.nanoTime());
        }
        if (args.containsKey("timeout")) args.get("timeout").setValue("15000");
        String addr = lc.startListening(args);

        String java = Paths.get(System.getProperty("java.home"), "bin", "java").toString();
        List<String> cmd = new ArrayList<String>();
        cmd.add(java);
        cmd.add("-agentlib:jdwp=transport=" + transport + ",address=" + addr + ",server=n,suspend=y");
        // 和普通运行（server/java-runner.mjs）同一套参数：编码、内存、栈都一样，行为才一样
        Collections.addAll(cmd, "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
            "-Dsun.stdout.encoding=UTF-8", "-Dsun.stderr.encoding=UTF-8",
            "-Xmx256m", "-XX:+UseSerialGC", "-Xss128m", "-cp", outDir, "Hot100Judge");
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.directory(new File(outDir));
        proc = pb.start();
        proc.getOutputStream().close();        // 读 System.in 的程序立刻拿到 EOF，不会干等
        tOut = pump(proc.getInputStream(), childOut);
        tErr = pump(proc.getErrorStream(), new FileOutputStream(FileDescriptor.err));
        // 被调的 JVM 起不来（比如这个 Java 环境里没有 jdk.jdwp.agent）时它会立刻退出：别傻等 accept 超时
        final ListeningConnector lc0 = lc;
        final Map<String, Connector.Argument> args0 = args;
        final Object[] got = new Object[1];
        Thread acc = new Thread(new Runnable() {
            public void run() { try { got[0] = lc0.accept(args0); } catch (Exception e) { got[0] = e; } }
        });
        acc.setDaemon(true);
        acc.start();
        while (acc.isAlive()) {
            acc.join(50);
            if (acc.isAlive() && !proc.isAlive()) {
                try { lc.stopListening(args); } catch (Exception ignore) { }
                tErr.join(1000);
                throw new IllegalStateException("NOJDWP 被调试的 Java 程序没能启动（退出码 " + proc.exitValue() + "）");
            }
        }
        if (got[0] instanceof Exception) throw (Exception) got[0];
        vm = (VirtualMachine) got[0];
        try { lc.stopListening(args); } catch (Exception ignore) { }
        erm = vm.eventRequestManager();

        ClassPrepareRequest userPrep = erm.createClassPrepareRequest();
        if (vm.canUseSourceNameFilters()) userPrep.addSourceNameFilter(userFile);
        userPrep.setSuspendPolicy(EventRequest.SUSPEND_ALL);
        userPrep.enable();
        ClassPrepareRequest judgePrep = erm.createClassPrepareRequest();
        judgePrep.addClassFilter("Hot100Judge");
        judgePrep.setSuspendPolicy(EventRequest.SUSPEND_ALL);
        judgePrep.enable();

        ExceptionRequest ex = erm.createExceptionRequest(null, true, true);
        ex.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
        recOnly.add(ex);
    }

    /* ---------------- 事件循环 ---------------- */

    static void loop() throws Exception {
        EventQueue q = vm.eventQueue();
        while (true) {
            EventSet es = q.remove(200);
            if (es == null) {
                // 死循环里有可能一个断点都碰不到（比如整个循环写在一行里）：靠这里按时间截住
                if (recording && System.currentTimeMillis() - recStart > maxMs) { stop("time", null); return; }
                continue;
            }
            for (Event e : es) {
                if (e instanceof VMDeathEvent || e instanceof VMDisconnectEvent) return;
                try {
                    if (e instanceof ClassPrepareEvent) onPrepare(((ClassPrepareEvent) e).referenceType());
                    else if (e instanceof BreakpointEvent) onBreakpoint((BreakpointEvent) e);
                    else if (e instanceof MethodExitEvent) onExit((MethodExitEvent) e);
                    else if (e instanceof ExceptionEvent) onException((ExceptionEvent) e);
                } catch (com.sun.jdi.VMDisconnectedException x) {
                    throw x;
                } catch (Exception x) {
                    // 某一步读不出来（对象刚好被回收之类）：这一步不记，接着录
                    System.err.println("[调试录制] 跳过一步：" + x);
                }
                if (truncBy == null && recording) {
                    if (nSteps >= maxSteps) truncBy = "steps";
                    else if (System.currentTimeMillis() - recStart > maxMs) truncBy = "time";
                    else if (valBytes > 6000000) truncBy = "size";
                }
                if (truncBy != null) { stop(truncBy, e); return; }
            }
            es.resume();
        }
    }

    static String capturedOut = null;

    /** 到上限了：把学生到现在为止的输出读出来，然后结束被调的 JVM（判题结果那几行就没有了，界面按「被截断」显示） */
    static void stop(String why, Event at) {
        truncBy = why;
        try {
            if (at == null) vm.suspend();
            if (judgeType != null) {
                Field bf = judgeType.fieldByName("DBG_BUF");
                ObjectReference bos = (ObjectReference) judgeType.getValue(bf);
                if (bos != null) {
                    ReferenceType bt = bos.referenceType();
                    Field buf = findField(bt, "buf"), cnt = findField(bt, "count");
                    int n = ((IntegerValue) bos.getValue(cnt)).value();
                    ArrayReference arr = (ArrayReference) bos.getValue(buf);
                    n = Math.min(n, 200000);
                    byte[] b = new byte[n];
                    if (n > 0) {
                        List<Value> vs = arr.getValues(0, n);
                        for (int i = 0; i < n; i++) b[i] = ((ByteValue) vs.get(i)).value();
                    }
                    capturedOut = new String(b, StandardCharsets.UTF_8);
                }
            }
        } catch (Exception ignore) { /* 读不到就没有输出 */ }
        try { vm.exit(1); } catch (Exception ignore) { }
    }

    static void onPrepare(ReferenceType rt) {
        if (rt.name().equals("Hot100Judge")) {
            judgeType = (ClassType) rt;
            outLenField = rt.fieldByName("DBG_OUTLEN");
            for (Method m : rt.methods()) {
                if (m.name().equals("dbgEnter")) enterM = m;
                if (m.name().equals("dbgExit")) exitM = m;
            }
            for (Method m : new Method[] { enterM, exitM }) {
                if (m == null) continue;
                BreakpointRequest br = erm.createBreakpointRequest(m.location());
                br.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
                br.enable();
            }
            return;
        }
        String src;
        try { src = rt.sourceName(); } catch (AbsentInformationException e) { return; }
        if (!src.equals(userFile)) return;
        userTypes.add(rt);
        for (Method m : rt.methods()) {
            if (m.isAbstract() || m.isNative()) continue;
            if (m.isSynthetic() && !m.name().startsWith("lambda$")) continue;
            if (m.isBridge()) continue;
            List<Location> locs;
            try { locs = m.allLineLocations(); } catch (AbsentInformationException e) { continue; }
            int set = 0;
            for (Location l : locs) {
                // 没写构造函数时，编译器补的那个默认构造函数的行号就是「class Solution {」那一行 —— 停在那里莫名其妙
                if (m.isConstructor() && isImplicitCtorLine(l.lineNumber(), shortName(rt.name()))) continue;
                BreakpointRequest br = erm.createBreakpointRequest(l);
                br.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
                br.enable();
                set++;
            }
            // 整个都是编译器补的默认构造函数：它「执行完了」那一步也不记
            if (m.isConstructor() && set == 0) implicitCtors.add(m);
        }
        MethodExitRequest mx = erm.createMethodExitRequest();
        mx.addClassFilter(rt);
        mx.setSuspendPolicy(EventRequest.SUSPEND_EVENT_THREAD);
        if (recording) mx.enable();
        recOnly.add(mx);
    }

    /** 类声明那一行，而且这一行上没有手写的构造函数（「class Node { Node(int k) {...} }」写在一行里时，那个构造函数要照常停） */
    static boolean isImplicitCtorLine(int line, String simple) {
        if (line < 1 || line > srcLines.length) return false;
        String s = srcLines[line - 1];
        if (!s.matches(".*\\b(class|record|enum|interface)\\b.*")) return false;
        return !java.util.regex.Pattern.compile("\\b" + java.util.regex.Pattern.quote(simple) + "\\s*\\(").matcher(s).find();
    }

    static void onBreakpoint(BreakpointEvent e) throws Exception {
        Method m = e.location().method();
        if (m.equals(enterM)) {
            recording = true;
            recThread = e.thread();
            if (recStart == 0) recStart = System.currentTimeMillis();
            shadow.clear();
            prevFid = -1;
            for (EventRequest r : recOnly) r.enable();
            return;
        }
        if (m.equals(exitM)) {
            recording = false;
            for (EventRequest r : recOnly) r.disable();
            return;
        }
        if (!recording || !e.thread().equals(recThread)) return;
        Snap s = snap(e.thread());
        int fid = assignFids(s, 0);
        int line = e.location().lineNumber();
        long code = e.location().codeIndex();
        // 一行编出了好几段行号表（同一行的几段前后挨着执行）：只算第一次。往回跳到同一行（循环）照常算
        if (fid == prevFid && line == prevLine && code > prevCode) { prevCode = code; return; }
        prevFid = fid; prevLine = line; prevCode = code;
        addStep(s, 0, line, 0, null);
    }

    static void onExit(MethodExitEvent e) throws Exception {
        if (!recording || !e.thread().equals(recThread)) return;
        Method m = e.method();
        if (m.isSynthetic() && !m.name().startsWith("lambda$")) return;
        if (m.isBridge() || implicitCtors.contains(m)) return;
        Snap s = snap(e.thread());
        int d = depthOf(s, 0);
        assignFids(s, 0);
        Value rv = e.returnValue();
        String ret = rv instanceof VoidValue || m.isConstructor() ? "{\"__t\":\"void\"}" : enc(rv, 0);
        addStep(s, 0, e.location().lineNumber(), 1, String.valueOf(intern(ret)));
        shadow.tailMap(d, true).clear();
        prevFid = -1;
    }

    static void onException(ExceptionEvent e) throws Exception {
        if (!recording || !e.thread().equals(recThread)) return;
        ObjectReference ex = e.exception();
        Snap s = snap(e.thread());
        int u = -1;
        for (int i = 0; i < s.win.size(); i++) if (isUser(s.win.get(i))) { u = i; break; }
        if (u < 0) return;                 // 学生的帧都不在了（比如外壳把它包成 InvocationTargetException）
        Location cl = e.catchLocation();
        if (cl != null) {
            // 在 JDK 里面就被接住了、根本没传到学生的代码：不算
            for (int j = 0; j < u; j++) if (s.win.get(j).location().method().equals(cl.method())) return;
        }
        String msg = shortName(ex.referenceType().name());
        try {
            Field dm = findField(ex.referenceType(), "detailMessage");
            Value v = dm == null ? null : ex.getValue(dm);
            if (v instanceof StringReference) msg += ": " + ((StringReference) v).value();
        } catch (Exception ignore) { }
        if (msg.length() > 300) msg = msg.substring(0, 300);
        assignFids(s, u);
        StackFrame f = s.win.get(u);
        addStep(s, u, f.location().lineNumber(), 2, js(msg));
        prevFid = -1;
    }

    /* ---------------- 调用栈 ---------------- */

    static final class Snap {
        int n;
        List<StackFrame> win;
    }

    static Snap snap(ThreadReference th) throws Exception {
        Snap s = new Snap();
        if (lastN > 0 && lastN <= WIN - 16) {
            s.win = th.frames();               // 栈不深：一次全拿（少一次往返）
            s.n = s.win.size();
            if (s.n > WIN) s.win = s.win.subList(0, WIN);
        } else {
            s.n = th.frameCount();
            s.win = th.frames(0, Math.min(s.n, WIN));
        }
        lastN = s.n;
        if (s.n <= WIN) {
            int u = -1;
            for (int i = 0; i < s.win.size(); i++) if (isUser(s.win.get(i))) u = i;
            if (u >= 0) base = s.n - 1 - u;
        }
        return s;
    }

    static boolean isUser(StackFrame f) {
        return userTypes.contains(f.location().declaringType());
    }

    /** 第 i 帧（0 = 最里层）的深度：最外层学生帧是 1。中间夹着的 JDK 帧（比如排序回调）也算层数，只要前后一致就行 */
    static int depthOf(Snap s, int i) {
        return (s.n - i) - Math.max(base, 0);
    }

    /** 给看得见的学生帧编号；返回第 top 帧的号 */
    static int assignFids(Snap s, int top) {
        int topDepth = depthOf(s, top);
        shadow.tailMap(topDepth, false).clear();
        int topFid = -1;
        for (int i = top; i < s.win.size(); i++) {
            StackFrame f = s.win.get(i);
            if (!isUser(f)) continue;
            int d = depthOf(s, i);
            Method m = f.location().method();
            Object[] en = shadow.get(d);
            int fid;
            if (en != null && en[1].equals(m)) fid = (Integer) en[0];
            else { fid = ++fidSeq; shadow.put(d, new Object[] { fid, m }); }
            if (i == top) topFid = fid;
        }
        return topFid;
    }

    static int fidAt(Snap s, int i) {
        Object[] en = shadow.get(depthOf(s, i));
        return en == null ? 0 : (Integer) en[0];
    }

    /* ---------------- 记一步 ---------------- */

    static Map<Long, String> stepCache = new HashMap<Long, String>();

    static void addStep(Snap s, int top, int line, int ev, String extra) throws Exception {
        stepCache = new HashMap<Long, String>();
        StringBuilder st = new StringBuilder("[");
        int shown = 0;
        for (int i = top; i < s.win.size() && shown < 30; i++) {
            StackFrame f = s.win.get(i);
            if (!isUser(f)) continue;
            if (shown++ > 0) st.append(',');
            Method m = f.location().method();
            st.append('[').append(fidAt(s, i)).append(',').append(js(fnName(m))).append(',')
              .append(f.location().lineNumber()).append(',').append(js(keyOf(m))).append(']');
        }
        st.append(']');

        StackFrame f = s.win.get(top);
        Method m = f.location().method();
        String mk = keyOf(m);
        Map<String, String> tmap = types.get(mk);
        StringBuilder lv = new StringBuilder("{");
        int nv = 0;
        if (!m.isStatic() && hasInstanceFields(m.declaringType())) {
            ObjectReference self = f.thisObject();
            if (self != null) {
                lv.append(js("this")).append(':').append(intern(enc(self, 0)));
                tmap.put("this", shortName(m.declaringType().name()));
                nv++;
            }
        }
        List<LocalVariable> vs;
        try { vs = f.visibleVariables(); } catch (AbsentInformationException e) { vs = Collections.emptyList(); }
        if (!vs.isEmpty()) {
            Map<LocalVariable, Value> got = f.getValues(vs);
            for (LocalVariable v : vs) {
                if (nv++ > 0) lv.append(',');
                String val;
                try { val = enc(got.get(v), 0); }
                catch (Exception ex) { val = "{\"__t\":\"repr\",\"v\":" + js("<显示不出来：" + ex.getClass().getSimpleName() + ">") + "}"; }
                lv.append(js(v.name())).append(':').append(intern(val));
                if (!tmap.containsKey(v.name())) tmap.put(v.name(), typeOf(v));
            }
        }
        lv.append('}');

        int outLen = 0;
        if (judgeType != null && outLenField != null) outLen = ((IntegerValue) judgeType.getValue(outLenField)).value();

        if (nSteps > 0) steps.append(',');
        steps.append('[').append(line).append(',').append(ev).append(',').append(depthOf(s, top)).append(',')
             .append(st).append(',').append(lv).append(',').append(outLen);
        if (extra != null) steps.append(',').append(extra);
        steps.append(']');
        nSteps++;
    }

    static String keyOf(Method m) {
        String k = methodKey.get(m);
        if (k == null) {
            k = "m" + methodKey.size();
            methodKey.put(m, k);
            types.put(k, new LinkedHashMap<String, String>());
        }
        return k;
    }

    static String fnName(Method m) {
        String n = m.name();
        if (n.equals("<init>")) return shortName(m.declaringType().name());
        if (n.equals("<clinit>")) return "static 初始化";
        if (n.startsWith("lambda$")) return "lambda";
        return n;
    }

    static String shortName(String cn) {
        String s = cn.substring(cn.lastIndexOf('.') + 1);
        int d = s.lastIndexOf('$');
        if (d >= 0 && d + 1 < s.length() && !Character.isDigit(s.charAt(d + 1))) s = s.substring(d + 1);
        return s;
    }

    static final Map<ReferenceType, Boolean> instFields = new HashMap<ReferenceType, Boolean>();

    static boolean hasInstanceFields(ReferenceType t) {
        Boolean b = instFields.get(t);
        if (b == null) {
            b = Boolean.FALSE;
            for (Field f : t.allFields()) if (!f.isStatic() && !f.isSynthetic()) { b = Boolean.TRUE; break; }
            instFields.put(t, b);
        }
        return b;
    }

    /** 变量的声明类型，写成源码里的样子：Map<Integer, List<String>>、int[][] */
    static String typeOf(LocalVariable v) {
        String g = v.genericSignature();
        if (g != null) {
            try { int[] p = { 0 }; return sig(g, p); } catch (Exception e) { /* 退回下面那个 */ }
        }
        return simpleTypeName(v.typeName());
    }

    static String simpleTypeName(String tn) {
        StringBuilder sb = new StringBuilder();
        for (String part : tn.split("(?=[<>,\\[\\] ])|(?<=[<>,\\[\\] ])")) {
            sb.append(part.matches("[\\w.$]+") ? shortName(part) : part);
        }
        return sb.toString();
    }

    static String sig(String g, int[] p) {
        char c = g.charAt(p[0]++);
        switch (c) {
            case 'I': return "int";
            case 'J': return "long";
            case 'Z': return "boolean";
            case 'C': return "char";
            case 'D': return "double";
            case 'F': return "float";
            case 'B': return "byte";
            case 'S': return "short";
            case 'V': return "void";
            case '[': return sig(g, p) + "[]";
            case '*': return "?";
            case '+': return "? extends " + sig(g, p);
            case '-': return "? super " + sig(g, p);
            case 'T': { int e = g.indexOf(';', p[0]); String n = g.substring(p[0], e); p[0] = e + 1; return n; }
            case 'L': {
                StringBuilder name = new StringBuilder();
                StringBuilder out = new StringBuilder();
                while (true) {
                    char d = g.charAt(p[0]);
                    if (d == ';') { p[0]++; out.append(shortName(name.toString().replace('/', '.'))); return out.toString(); }
                    if (d == '<') {
                        p[0]++;
                        out.append(shortName(name.toString().replace('/', '.')));
                        name.setLength(0);
                        out.append('<');
                        boolean first = true;
                        while (g.charAt(p[0]) != '>') { if (!first) out.append(", "); first = false; out.append(sig(g, p)); }
                        p[0]++;
                        out.append('>');
                        if (g.charAt(p[0]) == '.') { p[0]++; out.append('.'); continue; }
                        if (g.charAt(p[0]) == ';') { p[0]++; return out.toString(); }
                        continue;
                    }
                    name.append(d);
                    p[0]++;
                }
            }
            default: throw new IllegalArgumentException(g);
        }
    }

    /* ---------------- 把值变成 JSON（和 Python 那边 _lcdbg_enc 同一套格式） ---------------- */

    static final Map<Long, String> immutable = new HashMap<Long, String>();   // String / Integer 这些不会变，读一次就够

    static int intern(String json) {
        Integer i = vidx.get(json);
        if (i == null) {
            i = vals.size();
            vidx.put(json, i);
            vals.add(json);
            valBytes += json.length();
        }
        return i;
    }

    static String enc(Value v, int d) throws Exception {
        if (v == null) return "null";
        if (v instanceof PrimitiveValue) return prim((PrimitiveValue) v);
        ObjectReference o = (ObjectReference) v;
        long id = o.uniqueID();
        String hit = immutable.get(id);
        if (hit != null) return hit;
        if (o instanceof StringReference) {
            String s = ((StringReference) o).value();
            String r = s.length() <= 200 ? js(s)
                : "{\"__t\":\"str\",\"v\":" + js(s.substring(0, 200)) + ",\"more\":" + (s.length() - 200) + "}";
            immutable.put(id, r);
            return r;
        }
        long ck = id * 8 + d;
        hit = stepCache.get(ck);
        if (hit != null) return hit;
        String r = encObj(o, d);
        stepCache.put(ck, r);
        return r;
    }

    static String prim(PrimitiveValue p) {
        if (p instanceof BooleanValue) return String.valueOf(((BooleanValue) p).value());
        if (p instanceof IntegerValue || p instanceof ShortValue || p instanceof ByteValue) return String.valueOf(p.intValue());
        if (p instanceof LongValue) {
            long x = ((LongValue) p).value();
            return Math.abs(x) <= 9007199254740991L ? String.valueOf(x) : "{\"__t\":\"big\",\"v\":\"" + x + "\"}";
        }
        if (p instanceof CharValue) return "{\"__t\":\"char\",\"v\":" + js(String.valueOf(((CharValue) p).value())) + "}";
        if (p instanceof DoubleValue) return "{\"__t\":\"double\",\"v\":" + js(String.valueOf(((DoubleValue) p).value())) + "}";
        if (p instanceof FloatValue) return "{\"__t\":\"double\",\"v\":" + js(String.valueOf(((FloatValue) p).value())) + "}";
        return js(String.valueOf(p));
    }

    static final Set<String> BOXES = new HashSet<String>(java.util.Arrays.asList(
        "java.lang.Integer", "java.lang.Long", "java.lang.Short", "java.lang.Byte",
        "java.lang.Boolean", "java.lang.Character", "java.lang.Double", "java.lang.Float"));

    static String encObj(ObjectReference o, int d) throws Exception {
        ReferenceType t = o.referenceType();
        String cn = t.name();
        if (BOXES.contains(cn)) {
            String r = enc(o.getValue(findField(t, "value")), d);
            immutable.put(o.uniqueID(), r);
            return r;
        }
        if (o instanceof ArrayReference) return encArray((ArrayReference) o, d);
        String shape = shapeOf(t);
        if (shape.equals("list")) return encListNode(o);
        if (shape.equals("tree")) return encTreeNode(o);
        if (cn.contains("$$Lambda")) return repr("<lambda>");
        if (d >= 3) return "{\"__t\":\"deep\",\"v\":" + js(shortName(cn)) + "}";

        // 认得的 JDK 容器：沿着父类往上找（学生的 LRUCache extends LinkedHashMap 也认得）
        ClassType jdk = null;
        if (t instanceof ClassType) {
            for (ClassType c = (ClassType) t; c != null; c = c.superclass()) {
                if (KNOWN.contains(c.name())) { jdk = c; break; }
            }
        }
        if (jdk != null) {
            String r = encJdk(o, jdk.name(), d, t == jdk ? null : shortName(cn));
            if (r != null) return r;
        }
        if (isJdk(cn)) return repr("<" + shortName(cn) + ">");
        // 学生自己的类：列出字段
        List<Field> fs = new ArrayList<Field>();
        for (Field f : t.allFields()) if (!f.isStatic() && !f.isSynthetic()) fs.add(f);
        if (fs.size() > 24) fs = fs.subList(0, 24);
        Map<Field, Value> got = fs.isEmpty() ? Collections.<Field, Value>emptyMap() : o.getValues(fs);
        StringBuilder sb = new StringBuilder("{\"__t\":\"obj\",\"c\":").append(js(shortName(cn))).append(",\"v\":[");
        for (int i = 0; i < fs.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('[').append(js(fs.get(i).name())).append(',').append(enc(got.get(fs.get(i)), d + 1)).append(']');
        }
        return sb.append("]}").toString();
    }

    static boolean isJdk(String cn) {
        return cn.startsWith("java.") || cn.startsWith("javax.") || cn.startsWith("jdk.") || cn.startsWith("sun.") || cn.startsWith("com.sun.");
    }

    static String repr(String s) {
        return "{\"__t\":\"repr\",\"v\":" + js(s) + "}";
    }

    static String encArray(ArrayReference a, int d) throws Exception {
        int n = a.length();
        if (d >= 3) return "{\"__t\":\"deep\",\"v\":" + js(simpleTypeName(a.referenceType().name())) + "}";
        int k = Math.min(n, 60);
        List<Value> vs = k == 0 ? Collections.<Value>emptyList() : a.getValues(0, k);
        StringBuilder items = new StringBuilder();
        for (int i = 0; i < k; i++) { if (i > 0) items.append(','); items.append(enc(vs.get(i), d + 1)); }
        if (n <= 60) return "[" + items + "]";
        return "{\"__t\":\"list\",\"v\":[" + items + "],\"more\":" + (n - k) + "}";
    }

    /* 链表、二叉树按字段的样子认（和判题外壳一样）：val + next / val + left + right */
    static final Map<ReferenceType, String> shapes = new HashMap<ReferenceType, String>();
    static final Set<String> LIST_FIELDS = new HashSet<String>(java.util.Arrays.asList("val", "next", "random"));
    static final Set<String> TREE_FIELDS = new HashSet<String>(java.util.Arrays.asList("val", "left", "right", "next", "parent"));

    static String shapeOf(ReferenceType t) {
        String s = shapes.get(t);
        if (s == null) {
            s = "";
            if (!isJdk(t.name()) && !(t instanceof ArrayType)) {
                // 只有这几个字段时才按链表 / 二叉树画；多了别的（比如 LRU 的结点还有 key、prev）就老老实实列字段，免得丢信息
                Set<String> names = new HashSet<String>();
                for (Field f : t.allFields()) if (!f.isStatic() && !f.isSynthetic()) names.add(f.name());
                if (names.contains("val") && names.contains("left") && names.contains("right") && TREE_FIELDS.containsAll(names)) s = "tree";
                else if (names.contains("val") && names.contains("next") && LIST_FIELDS.containsAll(names)) s = "list";
            }
            shapes.put(t, s);
        }
        return s;
    }

    /** 结点的编号：同一个对象在整个录制过程里号码不变（和 Python 那边的 _lcdbg_nid 一样从 1 数起） */
    static final Map<Long, Integer> nodeIds = new HashMap<Long, Integer>();

    static int nodeId(ObjectReference o) {
        Integer n = nodeIds.get(o.uniqueID());
        if (n == null) { n = nodeIds.size() + 1; nodeIds.put(o.uniqueID(), n); }
        return n;
    }

    /** ids：每个结点的编号，界面靠它画「哪个变量指着哪个结点」；有环时 cycleAt = 最后一个结点的 next 指回第几个 */
    static String encListNode(ObjectReference head) throws Exception {
        StringBuilder sb = new StringBuilder(), ids = new StringBuilder();
        Map<Long, Integer> seen = new HashMap<Long, Integer>();
        ObjectReference cur = head;
        int n = 0;
        String tail = "";
        while (cur != null) {
            Integer at = seen.get(cur.uniqueID());
            if (at != null) { tail = ",\"cycle\":true,\"cycleAt\":" + at; break; }
            if (n >= 60) { tail = ",\"more\":true"; break; }
            seen.put(cur.uniqueID(), n);
            ReferenceType t = cur.referenceType();
            Field val = findField(t, "val"), next = findField(t, "next");
            Map<Field, Value> got = cur.getValues(java.util.Arrays.asList(val, next));
            if (n++ > 0) { sb.append(','); ids.append(','); }
            sb.append(enc(got.get(val), 1));
            ids.append(nodeId(cur));
            Value nx = got.get(next);
            cur = nx instanceof ObjectReference ? (ObjectReference) nx : null;
        }
        return "{\"__t\":\"ListNode\",\"v\":[" + sb + "],\"ids\":[" + ids + "]" + tail + "}";
    }

    /** 层序 + 空位（和力扣的写法一样）；ids 和 v 一一对应，空位是 null —— 界面靠编号认出「root 指着的是哪个结点」 */
    static String encTreeNode(ObjectReference root) throws Exception {
        List<String> out = new ArrayList<String>();
        List<Integer> ids = new ArrayList<Integer>();
        java.util.ArrayDeque<Object> q = new java.util.ArrayDeque<Object>();
        final Object hole = new Object();
        q.add(root);
        Set<Long> seen = new HashSet<Long>();
        int n = 0;
        String tail = "";
        while (!q.isEmpty() && n < 127) {
            Object x = q.poll();
            if (x == hole) { out.add("null"); ids.add(null); continue; }
            ObjectReference node = (ObjectReference) x;
            ReferenceType t = node.referenceType();
            if (!seen.add(node.uniqueID())) {
                // 同一个结点第二次出现：挂在两处，或者写坏了的树指回祖先。照样记下它是谁（界面要画出这根边），
                // 但不再往下展开 —— 不然指回祖先时会一直转下去（和 Python 那边一样）
                tail = ",\"shared\":true";
                out.add(enc(node.getValue(findField(t, "val")), 1));
                ids.add(nodeId(node));
                continue;
            }
            n++;
            Field val = findField(t, "val"), l = findField(t, "left"), r = findField(t, "right");
            Map<Field, Value> got = node.getValues(java.util.Arrays.asList(val, l, r));
            out.add(enc(got.get(val), 1));
            ids.add(nodeId(node));
            Value lv = got.get(l), rv = got.get(r);
            q.add(lv instanceof ObjectReference ? lv : hole);
            q.add(rv instanceof ObjectReference ? rv : hole);
        }
        for (Object x : q) if (x != hole) { tail += ",\"more\":true"; break; }
        // 按编号去掉末尾的空位（值本身是 null 的结点不能被误删）
        int end = ids.size();
        while (end > 0 && ids.get(end - 1) == null) end--;
        StringBuilder sb = new StringBuilder(), is = new StringBuilder();
        for (int i = 0; i < end; i++) {
            if (i > 0) { sb.append(','); is.append(','); }
            sb.append(out.get(i));
            is.append(ids.get(i) == null ? "null" : String.valueOf(ids.get(i)));
        }
        return "{\"__t\":\"TreeNode\",\"v\":[" + sb + "],\"ids\":[" + is + "]" + tail + "}";
    }

    /* ---------------- JDK 容器：直接读它们内部的字段（JDK 11 到 21 这些字段名都没变过） ---------------- */

    static final Set<String> KNOWN = new HashSet<String>(java.util.Arrays.asList(
        "java.util.ArrayList", "java.util.Vector", "java.util.LinkedList", "java.util.ArrayDeque",
        "java.util.PriorityQueue", "java.util.HashMap", "java.util.LinkedHashMap", "java.util.TreeMap",
        "java.util.HashSet", "java.util.LinkedHashSet", "java.util.TreeSet", "java.util.Arrays$ArrayList",
        "java.util.ImmutableCollections$ListN", "java.util.ImmutableCollections$List12",
        "java.util.ImmutableCollections$SubList",
        "java.util.Collections$UnmodifiableCollection", "java.util.Collections$UnmodifiableMap",
        "java.util.Collections$EmptyList", "java.util.Collections$EmptyMap", "java.util.Collections$EmptySet",
        "java.util.Collections$SingletonList",
        "java.lang.AbstractStringBuilder", "java.lang.StringBuilder", "java.lang.StringBuffer",
        "java.util.concurrent.atomic.AtomicInteger", "java.util.concurrent.atomic.AtomicLong",
        "java.util.concurrent.atomic.AtomicBoolean"));

    /** 返回 null = 读不出来（字段名对不上），交给调用方当成普通对象处理 */
    static String encJdk(ObjectReference o, String kind, int d, String userClass) throws Exception {
        List<Value> items = new ArrayList<Value>();
        int total;
        switch (kind) {
            case "java.util.ArrayList": case "java.util.Vector": {
                ArrayReference arr = (ArrayReference) get(o, kind, "elementData");
                total = intOf(get(o, kind, kind.endsWith("Vector") ? "elementCount" : "size"));
                if (arr != null && total > 0) items.addAll(arr.getValues(0, Math.min(total, 60)));
                return seq("list", items, total, d, userClass);
            }
            case "java.util.Arrays$ArrayList": {
                ArrayReference arr = (ArrayReference) get(o, kind, "a");
                total = arr == null ? 0 : arr.length();
                if (total > 0) items.addAll(arr.getValues(0, Math.min(total, 60)));
                return seq("list", items, total, d, userClass);
            }
            case "java.util.ImmutableCollections$ListN": {
                ArrayReference arr = (ArrayReference) get(o, kind, "elements");
                total = arr == null ? 0 : arr.length();
                Value sz = getOrNull(o, kind, "size");
                if (sz != null) total = intOf(sz);
                if (total > 0) items.addAll(arr.getValues(0, Math.min(total, 60)));
                return seq("list", items, total, d, userClass);
            }
            case "java.util.ImmutableCollections$List12": {
                Value e0 = get(o, kind, "e0"), e1 = get(o, kind, "e1");
                items.add(e0);
                // 只有一个元素时 e1 是一个内部用的占位对象（就是个 java.lang.Object）
                if (!(e1 instanceof ObjectReference && ((ObjectReference) e1).referenceType().name().equals("java.lang.Object"))) items.add(e1);
                return seq("list", items, items.size(), d, userClass);
            }
            case "java.util.Collections$SingletonList": {
                items.add(get(o, kind, "element"));
                return seq("list", items, 1, d, userClass);
            }
            case "java.util.Collections$EmptyList": return seq("list", items, 0, d, userClass);
            case "java.util.Collections$EmptySet": return seq("set", items, 0, d, userClass);
            case "java.util.Collections$EmptyMap": return map(new ArrayList<Value[]>(), 0, d, userClass);
            case "java.util.Collections$UnmodifiableCollection": {
                Value c = get(o, kind, "c");
                return c == null ? null : enc(c, d);
            }
            case "java.util.Collections$UnmodifiableMap": {
                Value m = get(o, kind, "m");
                return m == null ? null : enc(m, d);
            }
            case "java.util.ImmutableCollections$SubList": return null;
            case "java.util.LinkedList": {
                total = intOf(get(o, kind, "size"));
                Value cur = get(o, kind, "first");
                while (cur instanceof ObjectReference && items.size() < 60) {
                    ObjectReference n = (ObjectReference) cur;
                    Field item = findField(n.referenceType(), "item"), next = findField(n.referenceType(), "next");
                    Map<Field, Value> got = n.getValues(java.util.Arrays.asList(item, next));
                    items.add(got.get(item));
                    cur = got.get(next);
                }
                return seq("list", items, total, d, userClass);
            }
            case "java.util.ArrayDeque": {
                ArrayReference arr = (ArrayReference) get(o, kind, "elements");
                int head = intOf(get(o, kind, "head")), tail = intOf(get(o, kind, "tail"));
                int cap = arr.length();
                total = ((tail - head) % cap + cap) % cap;
                if (total > 0) {
                    List<Value> all = arr.getValues();
                    for (int i = 0; i < total && i < 60; i++) items.add(all.get((head + i) % cap));
                }
                return seq("deque", items, total, d, userClass);
            }
            case "java.util.PriorityQueue": {
                ArrayReference arr = (ArrayReference) get(o, kind, "queue");
                total = intOf(get(o, kind, "size"));
                if (arr != null && total > 0) items.addAll(arr.getValues(0, Math.min(total, 60)));
                return seq("heap", items, total, d, userClass);
            }
            case "java.util.HashMap": case "java.util.LinkedHashMap": {
                List<Value[]> es = new ArrayList<Value[]>();
                total = intOf(get(o, "java.util.HashMap", "size"));
                mapEntries(o, kind, es);
                return map(es, total, d, userClass);
            }
            case "java.util.TreeMap": {
                List<Value[]> es = new ArrayList<Value[]>();
                total = intOf(get(o, kind, "size"));
                treeEntries(get(o, kind, "root"), es);
                return map(es, total, d, userClass);
            }
            case "java.util.HashSet": case "java.util.LinkedHashSet": {
                ObjectReference m = (ObjectReference) get(o, "java.util.HashSet", "map");
                List<Value[]> es = new ArrayList<Value[]>();
                total = intOf(get(m, "java.util.HashMap", "size"));
                ClassType mk = null;
                for (ClassType c = (ClassType) m.referenceType(); c != null; c = c.superclass()) {
                    if (c.name().equals("java.util.LinkedHashMap") || c.name().equals("java.util.HashMap")) { mk = c; break; }
                }
                if (mk == null) return null;
                mapEntries(m, mk.name(), es);
                for (Value[] e : es) items.add(e[0]);
                return seq("set", items, total, d, userClass);
            }
            case "java.util.TreeSet": {
                ObjectReference m = (ObjectReference) get(o, kind, "m");
                if (m == null || !m.referenceType().name().equals("java.util.TreeMap")) return null;
                List<Value[]> es = new ArrayList<Value[]>();
                total = intOf(get(m, "java.util.TreeMap", "size"));
                treeEntries(get(m, "java.util.TreeMap", "root"), es);
                for (Value[] e : es) items.add(e[0]);
                return seq("set", items, total, d, userClass);
            }
            case "java.lang.AbstractStringBuilder": case "java.lang.StringBuilder": case "java.lang.StringBuffer": {
                String ab = "java.lang.AbstractStringBuilder";
                ArrayReference arr = (ArrayReference) get(o, ab, "value");
                int count = intOf(get(o, ab, "count"));
                Value coder = getOrNull(o, ab, "coder");
                int take = Math.min(count, 200);
                StringBuilder sb = new StringBuilder();
                if (arr != null && take > 0) {
                    boolean utf16 = coder != null && ((ByteValue) coder).value() == 1;
                    String elem = ((ArrayType) arr.referenceType()).componentTypeName();
                    if (elem.equals("char")) {
                        for (Value v : arr.getValues(0, take)) sb.append(((CharValue) v).value());
                    } else if (!utf16) {
                        for (Value v : arr.getValues(0, take)) sb.append((char) (((ByteValue) v).value() & 0xFF));
                    } else {
                        List<Value> bs = arr.getValues(0, take * 2);
                        for (int i = 0; i + 1 < bs.size(); i += 2) {
                            // JDK 的 UTF16 按本机字节序存：x86 是小端
                            int lo = ((ByteValue) bs.get(i)).value() & 0xFF, hi = ((ByteValue) bs.get(i + 1)).value() & 0xFF;
                            sb.append((char) (lo | (hi << 8)));
                        }
                    }
                }
                String s = sb.toString();
                return count <= 200 ? js(s) : "{\"__t\":\"str\",\"v\":" + js(s) + ",\"more\":" + (count - 200) + "}";
            }
            case "java.util.concurrent.atomic.AtomicInteger": case "java.util.concurrent.atomic.AtomicLong":
                return enc(get(o, kind, "value"), d);
            case "java.util.concurrent.atomic.AtomicBoolean":
                return String.valueOf(intOf(get(o, kind, "value")) != 0);
            default:
                return null;
        }
    }

    static void mapEntries(ObjectReference o, String kind, List<Value[]> out) throws Exception {
        if (kind.equals("java.util.LinkedHashMap")) {
            Value cur = get(o, kind, "head");
            while (cur instanceof ObjectReference && out.size() < 40) {
                ObjectReference n = (ObjectReference) cur;
                ReferenceType nt = n.referenceType();
                Field k = findField(nt, "key"), v = findField(nt, "value"), after = findField(nt, "after");
                Map<Field, Value> got = n.getValues(java.util.Arrays.asList(k, v, after));
                out.add(new Value[] { got.get(k), got.get(v) });
                cur = got.get(after);
            }
            return;
        }
        ArrayReference tab = (ArrayReference) get(o, "java.util.HashMap", "table");
        if (tab == null) return;
        for (Value b : tab.getValues()) {
            Value cur = b;
            while (cur instanceof ObjectReference && out.size() < 40) {
                ObjectReference n = (ObjectReference) cur;
                ReferenceType nt = n.referenceType();
                Field k = findField(nt, "key"), v = findField(nt, "value"), next = findField(nt, "next");
                Map<Field, Value> got = n.getValues(java.util.Arrays.asList(k, v, next));
                out.add(new Value[] { got.get(k), got.get(v) });
                cur = got.get(next);
            }
            if (out.size() >= 40) return;
        }
    }

    /** TreeMap 按中序（就是 key 从小到大）走 */
    static void treeEntries(Value root, List<Value[]> out) throws Exception {
        java.util.ArrayDeque<ObjectReference> st = new java.util.ArrayDeque<ObjectReference>();
        Value cur = root;
        while ((cur instanceof ObjectReference || !st.isEmpty()) && out.size() < 40) {
            while (cur instanceof ObjectReference) {
                ObjectReference n = (ObjectReference) cur;
                st.push(n);
                cur = n.getValue(findField(n.referenceType(), "left"));
            }
            ObjectReference n = st.pop();
            ReferenceType nt = n.referenceType();
            Field k = findField(nt, "key"), v = findField(nt, "value"), r = findField(nt, "right");
            Map<Field, Value> got = n.getValues(java.util.Arrays.asList(k, v, r));
            out.add(new Value[] { got.get(k), got.get(v) });
            cur = got.get(r);
        }
    }

    static String seq(String kind, List<Value> items, int total, int d, String userClass) throws Exception {
        StringBuilder sb = new StringBuilder();
        int k = Math.min(items.size(), 60);
        for (int i = 0; i < k; i++) { if (i > 0) sb.append(','); sb.append(enc(items.get(i), d + 1)); }
        StringBuilder r = new StringBuilder("{\"__t\":\"").append(kind).append('"');
        if (userClass != null) r.append(",\"c\":").append(js(userClass));
        r.append(",\"v\":[").append(sb).append(']');
        if (total > k) r.append(",\"more\":").append(total - k);
        return r.append('}').toString();
    }

    static String map(List<Value[]> es, int total, int d, String userClass) throws Exception {
        StringBuilder sb = new StringBuilder("{\"__t\":\"dict\"");
        if (userClass != null) sb.append(",\"c\":").append(js(userClass));
        sb.append(",\"v\":[");
        for (int i = 0; i < es.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('[').append(enc(es.get(i)[0], d + 1)).append(',').append(enc(es.get(i)[1], d + 1)).append(']');
        }
        sb.append(']');
        if (total > es.size()) sb.append(",\"more\":").append(total - es.size());
        return sb.append('}').toString();
    }

    static final Map<String, Field> fieldCache = new HashMap<String, Field>();

    /** 在 owner 这个类（按名字找，学生的子类往上找到它）里声明的字段 */
    static Value get(ObjectReference o, String owner, String name) throws Exception {
        Field f = ownerField(o, owner, name);
        if (f == null) throw new IllegalStateException("字段对不上：" + owner + "." + name);
        return o.getValue(f);
    }

    static Value getOrNull(ObjectReference o, String owner, String name) {
        Field f = ownerField(o, owner, name);
        return f == null ? null : o.getValue(f);
    }

    static Field ownerField(ObjectReference o, String owner, String name) {
        String key = owner + "#" + name;
        if (fieldCache.containsKey(key)) return fieldCache.get(key);
        Field hit = null;
        for (ReferenceType t = o.referenceType(); t != null; t = t instanceof ClassType ? ((ClassType) t).superclass() : null) {
            if (t.name().equals(owner)) {
                for (Field f : t.fields()) if (f.name().equals(name)) { hit = f; break; }
                break;
            }
        }
        fieldCache.put(key, hit);
        return hit;
    }

    /** 本类或父类里声明的字段（私有的也算） */
    static Field findField(ReferenceType t, String name) {
        for (ReferenceType c = t; c != null; c = c instanceof ClassType ? ((ClassType) c).superclass() : null) {
            for (Field f : c.fields()) if (f.name().equals(name) && !f.isStatic()) return f;
        }
        return null;
    }

    static int intOf(Value v) {
        if (v instanceof PrimitiveValue) return ((PrimitiveValue) v).intValue();
        return 0;
    }

    /* ---------------- 小工具 ---------------- */

    static String js(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20 || c == 0x2028 || c == 0x2029) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.append('"').toString();
    }

    /** 判题外壳写出来的那个 JSON 字符串（只有转义，没有别的结构） */
    static String parseJsonString(String s) {
        s = s.trim();
        if (s.length() < 2 || s.charAt(0) != '"') return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i < s.length() - 1; i++) {
            char c = s.charAt(i);
            if (c != '\\') { sb.append(c); continue; }
            char n = s.charAt(++i);
            switch (n) {
                case 'n': sb.append('\n'); break;
                case 'r': sb.append('\r'); break;
                case 't': sb.append('\t'); break;
                case 'b': sb.append('\b'); break;
                case 'f': sb.append('\f'); break;
                case 'u': sb.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16)); i += 4; break;
                default: sb.append(n);
            }
        }
        return sb.toString();
    }
}
