package dev.lss.xposed;

/**
 * Tuning knobs. Values are expressed in terms of what the 23.2 SystemUI sources
 * actually read, so each one has a traceable effect.
 */
public final class Config {
    private Config() {}

    /**
     * Tile budget per session, returned by {@code SessionWrapper.getMaxTiles()}.
     * SystemUI ships {@code MAX_TILES = 30}; this is hooked, not patched.
     */
    public static final int MAX_TILES = 120;

    /** Always allow long screenshots, even on low-RAM devices. Hooked. */
    public static final boolean IGNORE_LOW_RAM = true;

    /** Verbose logcat under tag LSS. */
    public static final boolean DEBUG = true;

    // --- used by FrameStitcher -------------------------------------------------

    /** Same acceptance thresholds as tools/stitchsim/stitchcheck.py. */
    public static final double MIN_CORR = 0.85;
    public static final double MAX_MAE = 6.0;
    public static final int MIN_OVERLAP_PX = 200;

    /** Downscale factor for the correlation search; 4 gives 65-105 ms per pair on x86. */
    public static final int DOWNSCALE = 4;

    // --- reserved for the inject-swipe fallback (not wired into SystemUI yet) ---

    /**
     * Frames per capture. SystemUI reads this from Settings.Secure at capture time
     * ({@code screenshot.scroll_max_pages}, default 3f), so prefer:
     * {@code adb shell settings put secure screenshot.scroll_max_pages 20}.
     */
    public static final int MAX_PAGES_HINT = 25;

    /** Fraction of screen height per synthetic swipe in the fallback path. */
    public static final float SWIPE_FRACTION = 0.55f;

    /** Hard stop for the fallback loop; each step costs a screenshot + settle. */
    public static final int MAX_FALLBACK_STEPS = 30;

    /** ms to wait after an injected swipe before grabbing the frame. */
    public static final int SWIPE_SETTLE_MS = 320;

    /** Rows at the top of each frame treated as a fixed header (excluded from matching). */
    public static final int STICKY_ROWS_DP = 56;
}
