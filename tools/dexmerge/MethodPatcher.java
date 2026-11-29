package r1tools;

import com.android.tools.smali.dexlib2.AccessFlags;
import com.android.tools.smali.dexlib2.DexFileFactory;
import com.android.tools.smali.dexlib2.Opcode;
import com.android.tools.smali.dexlib2.Opcodes;
import com.android.tools.smali.dexlib2.builder.MethodImplementationBuilder;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction11n;
import com.android.tools.smali.dexlib2.builder.instruction.BuilderInstruction11x;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.DexFile;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.MethodImplementation;
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef;
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod;
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * 方法级 DEX 补丁：把某个类的**指定方法**的实现整体换掉，其余一概不动。
 *
 * === 为什么不用 ClassReplacer ===
 * ClassReplacer 是整类替换。目标类 RSAUtils 有 15 个方法、5000 多行 smali，
 * 整类重写等于把混淆器产物再手抄一遍，任何一处抄错都可能让包跑不起来。
 * 这里只需要把 verify 的返回值固定住，改一个方法是最小改动面。
 *
 * === 语义 ===
 * 支持两种固定返回值：
 *   --bool-true   方法体 = `const/4 v0, 0x1; return v0`            （返回 Z）
 *   --bool-false  方法体 = `const/4 v0, 0x0; return v0`            （返回 Z）
 * 只处理「static 且返回 Z（boolean）」的方法，签名不符直接报错退出，
 * 绝不产出「以为改了实际没改」的静默结果。
 *
 * === 用法 ===
 *   java -cp baksmali-3.0.10-fat.jar:classes r1tools.MethodPatcher \
 *        <in.dex> <out.dex> <type> <methodName> --bool-true
 *
 * 例：
 *   ... r1tools.MethodPatcher front_fixed.dex front_patched.dex \
 *       Lcom/xiaofei/RSAUtils; verify --bool-true
 *
 * 安全约束：
 *   · 目标类必须存在，方法必须存在，且只能命中 1 个（重载歧义直接报错）
 *   · 方法必须 static（否则 v0 与 this 抢占寄存器语义混乱）
 *   · 返回类型必须是 Z
 *   · exepected 数量不符返回非零退出码
 */
public final class MethodPatcher {

    public static void main(String[] args) throws Exception {
        if (args.length < 5) {
            System.out.println("用法: MethodPatcher <in.dex> <out.dex> <type> <method> <--bool-true|--bool-false>");
            System.exit(2);
        }
        File in = new File(args[0]);
        File out = new File(args[1]);
        String type = args[2];
        String mname = args[3];
        String mode = args[4];

        if (!type.startsWith("L")) {
            type = "L" + type.replace('.', '/') + ";";
        }
        final boolean value;
        if ("--bool-true".equals(mode)) {
            value = true;
        } else if ("--bool-false".equals(mode)) {
            value = false;
        } else {
            throw new IllegalArgumentException("未知模式: " + mode);
        }

        DexFile dex = DexFileFactory.loadDexFile(in, Opcodes.getDefault());

        boolean found = false;
        int patched = 0;
        List<ClassDef> classes = new ArrayList<ClassDef>();

        for (ClassDef c : dex.getClasses()) {
            if (!c.getType().equals(type)) {
                classes.add(c);
                continue;
            }
            found = true;

            // 先确认目标方法唯一
            int hits = 0;
            for (Method m : c.getMethods()) {
                if (m.getName().equals(mname)) {
                    hits++;
                }
            }
            if (hits != 1) {
                throw new IllegalStateException(
                        type + "->" + mname + " 命中 " + hits + " 个重载，无法确定目标");
            }

            List<Method> methods = new ArrayList<Method>();
            for (Method m : c.getMethods()) {
                if (!m.getName().equals(mname)) {
                    methods.add(m);
                    continue;
                }
                if (!AccessFlags.STATIC.isSet(m.getAccessFlags())) {
                    throw new IllegalStateException(mname + " 不是 static，本工具只处理静态方法");
                }
                if (!"Z".equals(m.getReturnType())) {
                    throw new IllegalStateException(mname + " 返回 " + m.getReturnType() + "，不是 Z");
                }

                // 新方法体：const/4 v0, value ; return v0
                // 寄存器数 1、入参数量沿用原方法（p0.. 会映射到高位，v0 不与入参冲突）
                int ins = paramRegisterCount(m);
                MethodImplementationBuilder b = new MethodImplementationBuilder(1 + ins);
                b.addInstruction(new BuilderInstruction11n(
                        Opcode.CONST_4, 0, value ? 1 : 0));
                b.addInstruction(new BuilderInstruction11x(Opcode.RETURN, 0));
                MethodImplementation impl = b.getMethodImplementation();

                Method nm = new ImmutableMethod(
                        c.getType(),
                        m.getName(),
                        m.getParameters(),
                        m.getReturnType(),
                        m.getAccessFlags(),
                        m.getAnnotations(),
                        m.getHiddenApiRestrictions(),
                        impl);
                methods.add(nm);
                patched++;
                System.out.println("  已替换 " + type + "->" + mname
                        + describe(m.getParameterTypes()) + "  => " + (value ? "true" : "false"));
            }
            classes.add(new ImmutableClassDef(
                    c.getType(),
                    c.getAccessFlags(),
                    c.getSuperclass(),
                    c.getInterfaces(),
                    c.getSourceFile(),
                    c.getAnnotations(),
                    c.getFields(),
                    methods));
        }

        if (!found) {
            throw new IllegalStateException("找不到类 " + type);
        }
        if (patched != 1) {
            throw new IllegalStateException("替换数为 " + patched + "（应为 1），补丁未生效");
        }

        DexFile outDex = new ImmutableDexFile(Opcodes.getDefault(), classes);
        DexFileFactory.writeDexFile(out.getAbsolutePath(), outDex);
        System.out.println("产出 = " + out.getAbsolutePath() + " (" + out.length() + " B)");
    }

    /** non-static 方法要额外算 1 个 this。 */
    private static int paramRegisterCount(Method m) {
        int wide = 0;
        for (CharSequence t : m.getParameterTypes()) {
            String s = t.toString();
            if ("J".equals(s) || "D".equals(s)) {
                wide++;
            }
        }
        int n = m.getParameterTypes().size() + wide;
        if (!AccessFlags.STATIC.isSet(m.getAccessFlags())) {
            n++;
        }
        return n;
    }

    private static String describe(List<? extends CharSequence> ps) {
        StringBuilder sb = new StringBuilder("(");
        for (CharSequence p : ps) {
            sb.append(p);
        }
        return sb.append(")").toString();
    }

    /** 让 javac 不因未使用而告警。 */
    private static void unused(MethodImplementation x) {
    }
}
