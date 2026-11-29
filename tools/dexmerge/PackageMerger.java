package r1tools;

import com.android.tools.smali.dexlib2.DexFileFactory;
import com.android.tools.smali.dexlib2.Opcodes;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.DexFile;
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef;
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 从「源 dex」里挑出指定包前缀的类，合并进「目标 dex」。
 *
 * 用途：把小飞 EchoService 前置 dex 里的 com.xiaofei.miplay（232 个类）
 * 整包搬到我们的 hub dex 里 —— MiPlay 妙播（服务开关/声道/同步补偿/
 * 组队/局域网发现）全套实现都在那里，我们不可能重写 1800 个方法。
 *
 * === 为什么自己写，不用 DexMerger ===
 * DexMerger 是「目标 dex + 自研 dex + 钩子注入」，职责是注钩子；
 * 这里要的是「按包前缀筛选后并入」，语义不同，混在一起会让
 * 钩子注入那段变复杂。两个工具都基于 dexlib2，布局由库保证。
 *
 * === 用法 ===
 *   java r1tools.PackageMerger <src.dex> <dst.dex> <out.dex> <pkgPrefix>[,<pkgPrefix>...]
 *   例：... xiaofei.dex hub.dex out.dex com.xiaofei.miplay
 *
 * 同名类以**目标 dex 优先**（不覆盖我们自己的实现）。
 */
public final class PackageMerger {

    public static void main(String[] args) throws Exception {
        if (args.length < 4) {
            System.out.println("用法: PackageMerger <src.dex> <dst.dex> <out.dex> <pkg1[,pkg2]|@清单文件>");
            System.exit(2);
        }
        File src = new File(args[0]);
        File dst = new File(args[1]);
        File out = new File(args[2]);
        String[] pkgs = readSpec(args[3]);

        DexFile srcDex = DexFileFactory.loadDexFile(src, Opcodes.getDefault());
        DexFile dstDex = DexFileFactory.loadDexFile(dst, Opcodes.getDefault());

        // dst 先放，保证同名时目标优先
        Map<String, ClassDef> merged = new LinkedHashMap<String, ClassDef>();
        int dstCount = 0;
        for (ClassDef c : dstDex.getClasses()) {
            merged.put(c.getType(), c);
            dstCount++;
        }

        int taken = 0, dup = 0;
        for (ClassDef c : srcDex.getClasses()) {
            String t = c.getType();
            if (!match(t, pkgs)) continue;
            if (merged.containsKey(t)) { dup++; continue; }
            merged.put(t, ImmutableClassDef.of(c));
            taken++;
        }

        List<ClassDef> list = new ArrayList<ClassDef>(merged.values());
        DexFile outDex = new ImmutableDexFile(Opcodes.getDefault(), list);
        DexFileFactory.writeDexFile(out.getAbsolutePath(), outDex);

        System.out.println("目标类 = " + dstCount);
        System.out.println("搬迁类 = " + taken + "（跳过同名 " + dup + "）");
        System.out.println("输出类 = " + list.size());
        System.out.println("产出   = " + out.getAbsolutePath() + " (" + out.length() + " B)");
    }

    /**
     * 解析搬迁清单。
     *
     * ★ 为什么支持 @文件：MiPlay 的依赖链里有 R8 混淆出来的类名，形如
     *   org.xmlpull.v1.۟ۤ۠ۧۤ（阿拉伯文私有区字符）。这些字符在
     *   Windows 上传命令行时会按系统 ACP 编码，java 进程的 argv 里就变成
     *   问号，导致 match() 永远匹配不上 —— 表现为"搬迁类数量不变、也不报错"，
     *   极难定位（实测踩过：加了新类但 236 这个数字一点没动）。
     *   改成从 UTF-8 文件读清单，彻底绕开 argv 编码。
     *
     *   @path/to/list.txt  每行一个条目，# 开头为注释
     *   a,b,c              直接内联（仅适用于纯 ASCII 类名）
     */
    private static String[] readSpec(String arg) throws Exception {
        if (!arg.startsWith("@")) return arg.split(",");
        File f = new File(arg.substring(1));
        if (!f.exists()) throw new IllegalStateException("清单文件不存在: " + f);
        java.util.List<String> items = new java.util.ArrayList<String>();
        java.io.BufferedReader r = new java.io.BufferedReader(
                new java.io.InputStreamReader(new java.io.FileInputStream(f), "UTF-8"));
        try {
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.length() == 0 || line.startsWith("#")) continue;
                items.add(line);
            }
        } finally {
            r.close();
        }
        System.out.println("  清单文件 " + f.getName() + " → " + items.size() + " 项");
        return items.toArray(new String[0]);
    }

    /**
     * 匹配规则（两种都支持）：
     *   · 包名前缀：com.xiaofei.miplay      → Lcom/xiaofei/miplay/xxx;
     *   · 单个类全名：com.phicomm.speaker.player.model.MiPlayPlayer
     *                                       → Lcom/phicomm/speaker/player/model/MiPlayPlayer;
     * 第二种是必要的：MiPlayPlayer 在底包里**整个类都不存在**
     * （EasyPlayer 声明了这个字段，但类缺失，运行期字段类型解析会失败），
     * 它又不是包，只按包前缀匹配会漏掉它。
     */
    private static boolean match(String type, String[] pkgs) {
        if (type == null || !type.startsWith("L")) return false;
        for (int i = 0; i < pkgs.length; i++) {
            String p = pkgs[i].replace('.', '/');
            if (type.startsWith("L" + p + "/")) return true;   // 包
            if (type.equals("L" + p + ";")) return true;       // 单个类
        }
        return false;
    }
}
