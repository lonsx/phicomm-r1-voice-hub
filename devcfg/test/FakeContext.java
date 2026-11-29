package com.r1.devcfg;

import java.io.File;
import java.io.FileOutputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * 测试用的假 Context。
 *
 * 只实现 DeviceCfg 真正会调到的那几个方法（全走反射）：
 *   getFilesDir() / getSharedPreferences(String,int) / getPackageName()
 * getSharedPreferences 返回一个内存实现，且刻意**不跨实例共享** ——
 * 正是要复现真机上「device 进程内一份缓存」的语义。
 */
public final class FakeContext {

    private static final Map<String, FakePrefs> PREFS = new HashMap<String, FakePrefs>();
    private static File dir;

    private FakeContext() { }

    public static Object create() throws Exception {
        dir = new File(System.getProperty("java.io.tmpdir"), "devcfg_test_files");
        dir.mkdirs();
        File marker = new File(dir, "devcfg_test.txt");
        FileOutputStream fo = new FileOutputStream(marker);
        fo.write('x');
        fo.close();
        return new Impl();
    }

    public static final class Impl {
        public File getFilesDir() { return dir; }

        public String getPackageName() { return "com.phicomm.speaker.device"; }

        public FakePrefs getSharedPreferences(String name, int mode) {
            FakePrefs p = PREFS.get(name);
            if (p == null) {
                p = new FakePrefs();
                PREFS.put(name, p);
            }
            return p;
        }
    }

    /** 内存版 SharedPreferences，只实现 DeviceCfg 用到的 6 个方法 */
    public static final class FakePrefs {
        private final Map<String, Object> map = new HashMap<String, Object>();

        public Map<String, Object> getAll() { return map; }

        public String getString(String k, String def) {
            Object v = map.get(k);
            return v == null ? def : String.valueOf(v);
        }

        public FakeEditor edit() { return new FakeEditor(map); }
    }

    public static final class FakeEditor {
        private final Map<String, Object> src;
        private final Map<String, Object> pending = new HashMap<String, Object>();
        private final java.util.Set<String> removed = new java.util.HashSet<String>();

        FakeEditor(Map<String, Object> src) { this.src = src; }

        public FakeEditor putString(String k, String v) { pending.put(k, v); return this; }
        public FakeEditor putBoolean(String k, boolean v) { pending.put(k, Boolean.valueOf(v)); return this; }
        public FakeEditor putInt(String k, int v) { pending.put(k, Integer.valueOf(v)); return this; }
        public FakeEditor remove(String k) { removed.add(k); return this; }

        public boolean commit() {
            src.putAll(pending);
            for (String k : removed) src.remove(k);
            return true;
        }
    }
}
