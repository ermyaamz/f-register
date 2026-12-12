package android.telephony;

/**
 * Compile-time stand-in for Android's PreciseCallState, a system API the public SDK leaves out. It is only on the
 * helper's compile classpath (android/helper/build.gradle.kts) and never packaged: at run time Android's own class,
 * from the boot class path, is the one the helper gets. Only the methods the helper calls are declared.
 */
public final class PreciseCallState {
    private PreciseCallState() {}

    public int getRingingCallState() { throw new RuntimeException("stub"); }

    public int getForegroundCallState() { throw new RuntimeException("stub"); }

    public int getBackgroundCallState() { throw new RuntimeException("stub"); }
}
