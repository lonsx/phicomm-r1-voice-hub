package r1tools;

import com.android.tools.smali.dexlib2.AccessFlags;
import com.android.tools.smali.dexlib2.DexFileFactory;
import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.Opcodes;
import com.android.tools.smali.dexlib2.builder.MutableMethodImplementation;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.DexFile;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.MethodImplementation;
import com.android.tools.smali.dexlib2.iface.instruction.Instruction;
import com.android.tools.smali.dexlib2.iface.reference.MethodReference;
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef;
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod;
import com.android.tools.smali.dexlib2.immutable.instruction.ImmutableInstruction35c;
import com.android.tools.smali.dexlib2.immutable.reference.ImmutableMethodReference;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 用 dexlib2 做官方级 DEX 合并 + 钩子注入。
 *
 * === 为什么放弃手写字节补丁 ===
 * 原厂 EchoService 的 classes.dex 有 1498 个 annotations_directory，其内部
 * 布局与 AOSP 规范不一致（实测 method_annotation 是 {annotations_off, method_idx}，
 * 而不是规范里的 {method_idx, annotations_off}）。
 * 手写补丁要逐个重定位每一类指针，只要结构判断错一处，就会把字符串区或注解区
 * 写坏 —— 表现是 baksmali 报 "bad utf-8 byte" / "Invalid annotation visibility"，
 * 而且极难定位到底是哪个类。
 * dexlib2 是 baksmali/smali 的官方读写库，所有偏移、索引、字符串池都由它自己
 * 布局，我们只在对象模型层面表达意图。这也正是小智那个工程的做法。
 *
 * === 做的事 ===
 *   1. 读原厂 dex（EchoService_system.apk 里的 classes.dex）
 *   2. 读自研 hub dex
 *   3. 合入 hub 的全部类（与原厂同名则跳过并告警）
 *   4. 在 EchoService.onCreate() 的最后一条 return-void 之前插入
 *        invoke-static {p0}, Lcom/r1/hub/JanusHook;->start(Landroid/content/Context;)V
 *   5. 写出 merged dex
 *
 * === 寄存器约束 ===
 * 插入的 invoke-static 只用 p0 一个寄存器，是 35c 格式（4bit 寄存器），
 * p0 必须 < 16。EchoService.onCreate 的 .registers=4 / ins=1 → p0=v0 ✓
 *
 * 用法：
 *   java -cp baksmali-3.0.10-fat.jar:classes r1tools.DexMerger orig.dex hub.dex out.dex
 */
public final class DexMerger {

    private static final String CTX = "Landroid/content/Context;";

    /**
     * 注入规格。默认值 = player 包（EchoService），可以用命令行覆盖成 device 包。
     *
     * 命令行形式（全部可选，按位置）：
     *   orig.dex hub.dex out.dex [anchorClass] [anchorMethod] [anchorDesc]
     *        [hookClass] [hookMethod] [hookDesc]
     * 例（device 包，注入到 ExampleApp.onCreate）：
     *   ... Lcom/phicomm/speaker/device/ExampleApp; onCreate ()V
     *       Lcom/r1/devcfg/DevCfgHook; start (Landroid/content/Context;)V
     */
    private static String anchorClass = "Lcom/phicomm/speaker/player/EchoService;";
    private static String anchorMethod = "onCreate";
    private static String anchorDesc = "()V";
    private static String hookClass = "Lcom/r1/hub/JanusHook;";
    private static String hookMethod = "start";
    private static String hookDesc = "(Landroid/content/Context;)V";
    /** context = 取 p0；arg0 = 取第一个形参（静态/实例都按 pN 计） */
    private static String stage = "context";

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("用法: DexMerger <orig.dex> <hub.dex> <out.dex>"
                    + " [anchorClass anchorMethod anchorDesc hookClass hookMethod hookDesc]");
            System.exit(2);
        }
        if (args.length >= 6) {
            anchorClass = args[3];
            anchorMethod = args[4];
            anchorDesc = args[5];
        }
        if (args.length >= 9) {
            hookClass = args[6];
            hookMethod = args[7];
            hookDesc = args[8];
        }
        if (args.length >= 10) {
            stage = args[9];
        }
        File origFile = new File(args[0]);
        File hubFile = new File(args[1]);
        File outFile = new File(args[2]);

        Opcodes opcodes = Opcodes.forApi(21);
        DexFile orig = DexFileFactory.loadDexFile(origFile, opcodes);
        DexFile hub = DexFileFactory.loadDexFile(hubFile, opcodes);

        // hub 的类按类型去重
        Map<String, ClassDef> hubClasses = new LinkedHashMap<>();
        for (ClassDef cd : hub.getClasses()) {
            hubClasses.put(cd.getType(), cd);
        }

        // 原厂已有类型集合，用于冲突检测
        java.util.Set<String> origTypes = new java.util.HashSet<>();
        for (ClassDef cd : orig.getClasses()) {
            origTypes.add(cd.getType());
        }

        List<ClassDef> outClasses = new ArrayList<>();
        int origCount = 0;
        boolean hooked = false;
        for (ClassDef cd : orig.getClasses()) {
            origCount++;
            if (anchorClass.equals(cd.getType())) {
                outClasses.add(injectHook(cd));
                hooked = true;
            } else {
                outClasses.add(cd);
            }
        }
        if (!hooked) {
            throw new IllegalStateException("原厂 dex 里没找到 " + anchorClass);
        }

        int added = 0;
        for (Map.Entry<String, ClassDef> e : hubClasses.entrySet()) {
            if (origTypes.contains(e.getKey())) {
                System.out.println("  ! 跳过（原厂已存在）: " + e.getKey());
                continue;
            }
            outClasses.add(e.getValue());
            added++;
        }

        ImmutableDexFile merged = new ImmutableDexFile(opcodes, outClasses);
        DexFileFactory.writeDexFile(outFile.getAbsolutePath(), merged);

        System.out.println("原厂类 = " + origCount);
        System.out.println("hub 类 = " + hubClasses.size() + "（新增 " + added + "）");
        System.out.println("输出类 = " + outClasses.size());
        System.out.println("钩子   = " + (hooked ? "已注入" : "未注入"));
        System.out.println("产物   = " + outFile.getAbsolutePath()
                + " (" + outFile.length() + " B)");
    }

    private static ClassDef injectHook(ClassDef cd) {
        MethodReference hook = buildHookRef();

        List<Method> newMethods = new ArrayList<>();
        boolean done = false;
        for (Method m : cd.getMethods()) {
            if (!done && anchorMethod.equals(m.getName())
                    && descOf(m).equals(anchorDesc)) {

                MethodImplementation impl = m.getImplementation();
                if (impl == null) {
                    throw new IllegalStateException(anchorMethod + " 没有方法体");
                }
                MethodImplementation patched = inject(impl, hook, m);
                newMethods.add(new ImmutableMethod(
                        m.getDefiningClass(), m.getName(), m.getParameters(),
                        m.getReturnType(), m.getAccessFlags(), m.getAnnotations(),
                        m.getHiddenApiRestrictions(), patched));
                done = true;
                System.out.println("  已在 " + anchorClass + "->" + anchorMethod
                        + " 注入钩子（stage=" + stage + "）");
            } else {
                newMethods.add(m);
            }
        }
        if (!done) {
            throw new IllegalStateException(anchorClass + " 里没有 " + anchorMethod + anchorDesc);
        }
        return new ImmutableClassDef(
                cd.getType(), cd.getAccessFlags(), cd.getSuperclass(),
                cd.getInterfaces(), cd.getSourceFile(), cd.getAnnotations(),
                cd.getFields(), newMethods);
    }

    /**
     * 在最后一条 return-void 之前插入 invoke-static。
     * MutableMethodImplementation(impl) 会复制原指令并保留 try/catch 结构。
     */
    private static MethodImplementation inject(
            MethodImplementation impl, MethodReference hook, Method m) {

        MutableMethodImplementation mmi = new MutableMethodImplementation(impl);

        java.util.List<com.android.tools.smali.dexlib2.builder.BuilderInstruction> list =
                mmi.getInstructions();
        int total = list.size();
        if (total == 0) {
            throw new IllegalStateException(anchorMethod + " 指令为空");
        }

        /* ★ head 模式：stage 写成 "arg0@head" / "context@head" 时，
         *   把钩子插到方法**开头**而不是末尾。
         *
         * 为什么需要：默认插在最后一条 return-void 之前，
         * 一旦方法中途抛异常或被提前 return，钩子就永远执行不到。
         * 实测踩过：ExampleANTEngineInitializer.onEngineInitDone 里
         * 注册了 30 多个 handler，其中任何一步抛异常都会被框架吞掉，
         * 末尾的 DevCfgHook.onEngine0 就静默不执行 ——
         * 表现是 devcfg 的 /health 里 engine 恒为 false，
         * 而且不会留下任何异常日志，极难定位。
         *
         * 插到开头的好处：engine 一进来就交给 devcfg，
         * 后面无论发生什么都不影响配置能力的装配。 */
        boolean atHead = stage != null && stage.endsWith("@head");
        String stageBase = atHead ? stage.substring(0, stage.length() - 5) : stage;

        // 从后往前找最后一条 return-void
        int target = -1;
        for (int i = total - 1; i >= 0; i--) {
            if (list.get(i).getOpcode() == Opcode.RETURN_VOID) {
                target = i;
                break;
            }
        }
        if (target < 0) {
            throw new IllegalStateException(anchorMethod + " 里没有 return-void");
        }
        if (atHead) {
            target = 0;
        }

        int paramRegs = countParamRegisters(m);
        int p0 = impl.getRegisterCount() - paramRegs;
        if (p0 < 0 || p0 > 0xF) {
            throw new IllegalStateException("p0=v" + p0 + " 超出 35c 的 4bit 范围");
        }
        // arg0 阶段：取第一个形参。实例方法 p0=this，形参从 p1 起。
        int use = p0;
        if ("arg0".equals(stageBase)) {
            use = p0 + 1;
            if (paramRegs < 2) {
                throw new IllegalStateException("arg0 阶段要求方法至少有 1 个形参（实参寄存器 p"
                        + use + "）");
            }
            if (use > 0xF) {
                throw new IllegalStateException("p" + (use - p0) + "=v" + use
                        + " 超出 35c 的 4bit 范围");
            }
        }

        com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction35c call =
                new com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction35c(
                        Opcode.INVOKE_STATIC, 1, use, 0, 0, 0, 0, hook);
        mmi.addInstruction(target, call);
        return mmi;
    }

    /** 把方法的参数与返回值拼成 smali 风格的描述符，如 (ILjava/lang/String;)V */
    private static String descOf(Method m) {
        StringBuilder sb = new StringBuilder("(");
        for (CharSequence p : m.getParameterTypes()) {
            sb.append(p.toString());
        }
        sb.append(')').append(m.getReturnType());
        return sb.toString();
    }

    /** 把 hookDesc 解析成 MethodReference 的参数列表 */
    private static MethodReference buildHookRef() {
        String inner = hookDesc;
        if (inner.startsWith("(")) inner = inner.substring(1);
        int close = inner.indexOf(')');
        if (close < 0) throw new IllegalStateException("hookDesc 格式错误: " + hookDesc);
        String ps = inner.substring(0, close);
        String ret = inner.substring(close + 1);

        List<String> params = new ArrayList<>();
        int i = 0;
        while (i < ps.length()) {
            char c = ps.charAt(i);
            if (c == 'L') {
                int e = ps.indexOf(';', i);
                if (e < 0) throw new IllegalStateException("hookDesc 类型未闭合: " + hookDesc);
                params.add(ps.substring(i, e + 1));
                i = e + 1;
            } else if (c == '[') {
                int j = i;
                while (j < ps.length() && ps.charAt(j) == '[') j++;
                if (j < ps.length() && ps.charAt(j) == 'L') {
                    int e = ps.indexOf(';', j);
                    params.add(ps.substring(i, e + 1));
                    i = e + 1;
                } else {
                    params.add(ps.substring(i, j + 1));
                    i = j + 1;
                }
            } else {
                params.add(String.valueOf(c));
                i++;
            }
        }
        return new ImmutableMethodReference(hookClass, hookMethod, params, ret);
    }

    private static int countParamRegisters(Method m) {
        int words = 0;
        for (CharSequence p : m.getParameterTypes()) {
            String t = p.toString();
            words += ("J".equals(t) || "D".equals(t)) ? 2 : 1;
        }
        if ((m.getAccessFlags() & AccessFlags.STATIC.getValue()) == 0) {
            words += 1;      // this
        }
        return words;
    }
}
