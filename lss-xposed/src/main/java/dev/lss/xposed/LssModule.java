package dev.lss.xposed;

import android.util.Log;

import java.lang.reflect.Method;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Hooks that raise the scroll-capture limits which actually gate the feature on
 * LineageOS 23.2. Verified against the 23.2 sources:
 *
 * <ol>
 *   <li>{@code ScrollCaptureExecutor.allowLongScreenshots()} returns
 *       {@code !isLowRamDevice}; a false here means the chip never appears at all.</li>
 *   <li>{@code ScrollCaptureClient$SessionWrapper.getMaxTiles()} returns the constant
 *       {@code MAX_TILES = 30}. Hooking the <em>method</em> is required: MAX_TILES is a
 *       {@code private static final int}, so javac inlines it at every use site and
 *       rewriting the field would have no effect.</li>
 * </ol>
 *
 * NOT hookable, needs a source patch: {@code TILES_PER_PAGE} is used in constructor
 * arithmetic and is likewise inlined (ScrollCaptureClient.java:270). Same for
 * MAX_HEIGHT, which is declared in ScrollCaptureController but never referenced.
 *
 * <p>MAX_PAGES is read from Settings.Secure at capture time, so prefer
 * {@code settings put secure screenshot.scroll_max_pages 20} over any hook.
 */
public class LssModule implements IXposedHookLoadPackage {

    private static final String TAG = "LSS";
    private static final String SYSTEMUI = "com.android.systemui";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!SYSTEMUI.equals(lpparam.packageName)) return;
        log("attached to " + lpparam.packageName + " (" + lpparam.processName + ")");

        hookAllowLongScreenshots(lpparam);
        hookMaxTiles(lpparam);
    }

    private void hookAllowLongScreenshots(XC_LoadPackage.LoadPackageParam lp) {
        try {
            Class<?> cls = XposedHelpers.findClass(
                    "com.android.systemui.screenshot.scroll.ScrollCaptureExecutor", lp.classLoader);
            XposedBridge.hookAllMethods(cls, "allowLongScreenshots", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (Config.IGNORE_LOW_RAM) {
                        param.setResult(Boolean.TRUE);
                    }
                    log("allowLongScreenshots -> true");
                }
            });
        } catch (Throwable t) {
            log("allowLongScreenshots hook failed: " + t);
        }
    }

    private void hookMaxTiles(XC_LoadPackage.LoadPackageParam lp) {
        try {
            Class<?> cls = XposedHelpers.findClass(
                    "com.android.systemui.screenshot.scroll.ScrollCaptureClient$SessionWrapper",
                    lp.classLoader);
            XposedBridge.hookAllMethods(cls, "getMaxTiles", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    param.setResult(Config.MAX_TILES);
                    log("getMaxTiles -> " + Config.MAX_TILES);
                }
            });
        } catch (Throwable t) {
            log("getMaxTiles hook failed: " + t);
        }
    }

    private static void log(String msg) {
        if (Config.DEBUG) Log.i(TAG, msg);
    }
}
