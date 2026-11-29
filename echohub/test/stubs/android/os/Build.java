package android.os;

/** JVM 测试桩：只为让 Hub 能在桌面上跑起来，不参与打包 */
public final class Build {
    public static final String MODEL = "R1-TEST";
    public static final String BRAND = "phicomm";
    public static final String DEVICE = "R1";
    public static final class VERSION {
        public static final String RELEASE = "5.1.1";
        public static final int SDK_INT = 22;
    }
}
