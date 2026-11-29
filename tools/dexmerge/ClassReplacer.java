package r1tools;

import com.android.tools.smali.dexlib2.DexFileFactory;
import com.android.tools.smali.dexlib2.Opcodes;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.DexFile;
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 用「补丁 dex」里的类**替换**「目标 dex」里的同名类。
 *
 * 与 PackageMerger 的区别只有一条，但很关键：
 *   PackageMerger 遇到同名类**跳过**（目标优先）—— 只会新增，绝不覆盖原厂；
 *   ClassReplacer  遇到同名类**替换**（补丁优先）—— 专门用来改原厂类。
 *
 * 为什么需要它：MiPlay 服务端必须挂在 :NetPlayer 进程的原厂
 * com.phicomm.speaker.player.NetPlayerService 上（MiPlayHost 就是 bind 它、
 * 按 action "com.phicomm.speaker.player.MiPlay.BIND" 取 Binder）。
 * 原厂 onBind 只返回 mPlayer 的 Binder，所以必须在原厂类里加分支 ——
 * 这是唯一一处「必须修改原厂字节码」的地方，所以单独做成一个工具，
 * 让改动范围一眼可见：补丁源是 tools/patch/*.smali，仓库里可审可 diff。
 *
 * === 用法 ===
 *   java r1tools.ClassReplacer <patch.dex> <dst.dex> <out.dex> [type1,type2...]
 *     patch.dex  由 smali 汇编 tools/patch/ 下的补丁 smali 得到
 *     dst.dex    原厂 classes.dex（或其后续合并产物）
 *     type       要替换的类，smali 描述符形式，如
 *                Lcom/phicomm/speaker/player/NetPlayerService;
 *                省略则替换 patch.dex 里的全部类
 *
 * 安全约束（任一不满足直接退出，绝不产出「静默无效」的包）：
 *   · 指定的每个类型必须在 dst.dex 里**已经存在**（替换，而不是新增）
 *   · patch.dex 必须含有该类型
 *   · 替换数量为 0 时报错退出（说明补丁根本没生效）
 */
public final class ClassReplacer {

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.out.println("用法: ClassReplacer <patch.dex> <dst.dex> <out.dex> [type1,type2]");
            System.exit(2);
        }
        File patchF = new File(args[0]);
        File dstF = new File(args[1]);
        File outF = new File(args[2]);

        DexFile patchDex = DexFileFactory.loadDexFile(patchF, Opcodes.getDefault());
        DexFile dstDex = DexFileFactory.loadDexFile(dstF, Opcodes.getDefault());

        Map<String, ClassDef> patches = new LinkedHashMap<String, ClassDef>();
        for (ClassDef c : patchDex.getClasses()) {
            patches.put(c.getType(), c);
        }

        java.util.Set<String> wanted = new java.util.HashSet<String>();
        if (args.length >= 4 && args[3].trim().length() > 0) {
            for (String s : args[3].split(",")) {
                String t = s.trim();
                if (t.length() == 0) continue;
                if (!t.startsWith("L")) t = "L" + t.replace('.', '/') + ";";
                wanted.add(t);
            }
        } else {
            wanted.addAll(patches.keySet());
        }

        // 目标 dex 全部类按原顺序保留
        List<ClassDef> out = new ArrayList<ClassDef>();
        java.util.Set<String> seen = new java.util.HashSet<String>();
        int replaced = 0;
        for (ClassDef c : dstDex.getClasses()) {
            String t = c.getType();
            if (wanted.contains(t)) {
                ClassDef p = patches.get(t);
                if (p == null) {
                    throw new IllegalStateException("补丁 dex 里没有 " + t + "，无法替换");
                }
                out.add(p);
                seen.add(t);
                replaced++;
                System.out.println("  替换 " + t);
            } else {
                out.add(c);
            }
        }

        // 指定的类在原厂里不存在 → 说明类名写错了，不是替换而是新增，拒绝
        for (String t : wanted) {
            if (!seen.contains(t)) {
                throw new IllegalStateException("目标 dex 里没有 " + t
                        + " —— 这是新增而非替换，检查类名是否写错");
            }
        }
        if (replaced == 0) {
            throw new IllegalStateException("替换数为 0，补丁未生效");
        }

        DexFile outDex = new ImmutableDexFile(Opcodes.getDefault(), out);
        DexFileFactory.writeDexFile(outF.getAbsolutePath(), outDex);

        System.out.println("原厂类 = " + (out.size() - (patches.size() - replaced)));
        System.out.println("替换类 = " + replaced);
        System.out.println("输出类 = " + out.size());
        System.out.println("产出   = " + outF.getAbsolutePath() + " (" + outF.length() + " B)");
    }
}
