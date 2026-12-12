package hev.htproxy;

/**
 * JNI binding for the hev-socks5-tunnel native library (MIT).
 *
 * The native library is built from source (pinned commit) by the CI workflow.
 * It registers these natives at library-load time.
 */
public final class TProxyService {
    static {
        System.loadLibrary("hev-socks5-tunnel");
    }

    private TProxyService() {}

    public static native boolean TProxyStartService(String config_path, int fd);

    public static native boolean TProxyStopService();

    public static native boolean TProxyIsRunning();

    public static native long[] TProxyGetStats();
}
