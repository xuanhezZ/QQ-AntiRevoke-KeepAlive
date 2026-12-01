package com.ModQQ.Keep

import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

class AIOKeepHook : IXposedHookLoadPackage {
    override fun handleLoadPackage(lp: XC_LoadPackage.LoadPackageParam) {
        if (lp.packageName != "android") return
        runCatching {
            val ar = XposedHelpers.findClass("com.android.server.wm.ActivityRecord", lp.classLoader)
            XposedBridge.hookAllMethods(ar, "addToStopping", object : XC_MethodHook() {
                override fun beforeHookedMethod(p: MethodHookParam) {
                    val r = p.thisObject ?: return
                    if (XposedHelpers.getObjectField(r, "packageName") != QQ) return
                    val n = XposedHelpers.getObjectField(r, "shortComponentName") as? String ?: return
                    if (n.replace("/.", ".") == KEEP) {
                        p.result = null
                        log("skip stopping: $n")
                    }
                }
            })
            log("addToStopping hooked")
        }.onFailure { log("keepAlive fail: ${it.message}") }
    }

    private fun log(s: String) {
        if (runCatching {
            Class.forName("android.os.SystemProperties")
                .getMethod("get", String::class.java)
                .invoke(null, LOG_PROP) == "1"
        }.getOrDefault(false)) {
            XposedBridge.log("$TAG: $s")
        }
    }

    companion object {
        const val TAG = "QQAIOKeep"
        const val QQ = "com.tencent.mobileqq"
        const val KEEP = "com.tencent.mobileqq.activity.SplashActivity"
        const val LOG_PROP = "qqaiokeep.log"
    }
}
