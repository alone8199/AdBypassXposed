package com.workbuddy.adbypass;

import android.app.Application;
import android.content.Context;
import android.os.Bundle;

import java.lang.reflect.Constructor;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage.LoadPackageParam;

/**
 * AdBypassHook —— 配合 LSPatch(本地模式/嵌入模式) 使用的 Xposed 模块
 * 目标: 悦畅享 com.yuechangxiangv.app (v3.5.0)
 *
 * 逻辑:
 *   - hook ClassLoader.loadClass 感知任意 ClassLoader 加载的广告 SDK 类
 *     (本 APK 有加固壳, 业务 dex 运行时动态解密; GDT/百度插件由独立 DexClassLoader 加载)
 *   - 激励视频: 拦截 show -> 直接触发奖励回调 + 完播 + 关闭
 *   - 开屏/插屏: 拦截 show -> 直接触发结束回调, 不展示
 *   - 所有异常与崩溃堆栈写入 /sdcard/Download/AdBypassXposed/AdBypass.log
 *   - 若在该目录创建空文件 disable, 模块只记日志不生效(紧急恢复用)
 */
public class AdBypassHook implements IXposedHookLoadPackage {

    private static final String TAG = "[AdBypass] ";
    private static final String TARGET_PKG = "com.yuechangxiangv.app";

    private static final Set<Class<?>> PROCESSED =
            Collections.synchronizedSet(new HashSet<Class<?>>());
    private static final Set<Member> HOOKED_MEMBERS =
            Collections.synchronizedSet(new HashSet<Member>());

    private static final ThreadLocal<Boolean> IN_HOOK = new ThreadLocal<Boolean>() {
        @Override
        protected Boolean initialValue() {
            return Boolean.FALSE;
        }
    };

    private static final String[] SETTER_NAMES = {
            "setRewardADListener", "setRewardVideoAdListener", "setRewardVideoAdRewardListener",
            "setRewardAdListener", "setSplashAdListener", "setSplashADListener", "setSplashListener",
            "setAdInteractionListener", "setSplashAdInteractionListener", "setRewardAdInteractionListener",
            "setAdListener", "setADListener", "setListener",
            "setInterstitialADListener", "setUnifiedInterstitialADListener", "setRewardListener"
    };

    private static final String[] CLOSE_NAMES = {
            "onADClose", "onAdClose", "onADClosed", "onVideoClose", "onAdClosed"
    };

    private static final String[] SPLASH_SHOW_NAMES = {
            "onADLoaded", "onADPresent", "onADExposure", "onAdShow", "onADShow",
            "onAdPresent", "onSplashShow", "onSplashLoadSuccess"
    };

    private static final String[] SPLASH_DONE_NAMES = {
            "onADTimeOver", "onADClosed", "onADDismissed", "onSplashDismiss",
            "onSplashClose", "onAdSkip", "onADSkip", "onADClose", "onADClose", "onVideoClose"
    };

    private static final Map<Object, Object> CSJ_REWARD =
            Collections.synchronizedMap(new WeakHashMap<Object, Object>());
    private static final Map<Object, Object> CSJ_SPLASH =
            Collections.synchronizedMap(new WeakHashMap<Object, Object>());
    private static final Map<Object, Object> GDT_REWARD =
            Collections.synchronizedMap(new WeakHashMap<Object, Object>());
    private static final Map<Object, Object> GDT_SPLASH =
            Collections.synchronizedMap(new WeakHashMap<Object, Object>());
    private static final Map<Object, Object> GDT_INTER =
            Collections.synchronizedMap(new WeakHashMap<Object, Object>());
    private static final Map<Object, Object> BAIDU_REWARD =
            Collections.synchronizedMap(new WeakHashMap<Object, Object>());
    private static final Map<Object, Object> BAIDU_SPLASH =
            Collections.synchronizedMap(new WeakHashMap<Object, Object>());

    private static Object lastCsjReward, lastCsjSplash, lastGdtReward, lastGdtSplash,
            lastGdtInter, lastBaiduReward, lastBaiduSplash;

    @Override
    public void handleLoadPackage(LoadPackageParam lpparam) throws Throwable {
        AdBypassLog.init(null);
        if (lpparam == null || !TARGET_PKG.equals(lpparam.packageName)) return;

        AdBypassLog.i(TAG, "loaded in " + lpparam.packageName + ", classloader=" + lpparam.classLoader);
        XposedBridge.log(TAG + "loaded in " + lpparam.packageName);

        try {
            installCrashHandler();
        } catch (Throwable t) {
            AdBypassLog.e(TAG, "installCrashHandler failed", t);
        }

        if (AdBypassLog.isDisabled()) {
            AdBypassLog.i(TAG, "disabled by flag file; hooks NOT installed");
            XposedBridge.log(TAG + "disabled by flag file");
            return;
        }

        try {
            XposedHelpers.findAndHookMethod(Application.class, "attach", Context.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                AdBypassLog.attachContext((Context) param.thisObject);
                                AdBypassLog.i(TAG, "Application attached: "
                                        + param.thisObject.getClass().getName());
                            } catch (Throwable t) {
                                AdBypassLog.e(TAG, "attach hook", t);
                            }
                        }
                    });
        } catch (Throwable t) {
            AdBypassLog.e(TAG, "hook Application.attach failed", t);
        }

        try {
            XposedHelpers.findAndHookMethod(ClassLoader.class, "loadClass", String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (Boolean.TRUE.equals(IN_HOOK.get())) return;
                            try {
                                Object r = param.getResult();
                                Object a = param.args[0];
                                if (!(r instanceof Class) || !(a instanceof String)) return;
                                String cn = (String) a;
                                if (!isAdClassName(cn)) return;
                                IN_HOOK.set(Boolean.TRUE);
                                try {
                                    processClass((Class<?>) r);
                                } catch (Throwable t) {
                                    AdBypassLog.e(TAG, "processClass " + cn + " failed", t);
                                } finally {
                                    IN_HOOK.set(Boolean.FALSE);
                                }
                            } catch (Throwable t) {
                                AdBypassLog.e(TAG, "loadClass hook", t);
                            }
                        }
                    });
        } catch (Throwable t) {
            AdBypassLog.e(TAG, "hook ClassLoader.loadClass failed", t);
            XposedBridge.log(TAG + "hook loadClass fail: " + t);
        }
    }

    private static void installCrashHandler() {
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread t, Throwable e) {
                try {
                    AdBypassLog.crash("app", t, e);
                } catch (Throwable ignored) {
                }
                if (prev != null) {
                    prev.uncaughtException(t, e);
                }
            }
        });
    }

    private static boolean isAdClassName(String cn) {
        return cn.startsWith("com.bytedance.sdk.openadsdk.")
                || cn.startsWith("com.byazt.")
                || cn.startsWith("com.qq.e.")
                || cn.startsWith("com.baidu.mobads.");
    }

    /** 只替换 void/boolean 返回的方法, 避免返回 null 给调用方引发空指针崩溃 */
    private static boolean canReplace(Method m) {
        Class<?> r = m.getReturnType();
        return r == void.class || r == boolean.class;
    }

    // ---------------------------------------------------------------
    // 分发
    // ---------------------------------------------------------------
    private void processClass(final Class<?> clazz) {
        if (clazz == null) return;
        if (!PROCESSED.add(clazz)) return;
        final String name = clazz.getName();
        AdBypassLog.i(TAG, "seen ad class " + name);

        if ("com.qq.e.ads.rewardvideo.RewardVideoAD".equals(name)) { hookGdtReward(clazz); return; }
        if ("com.qq.e.ads.splash.SplashAD".equals(name)) { hookGdtSplash(clazz); return; }
        if ("com.qq.e.ads.interstitial2.UnifiedInterstitialAD".equals(name)
                || "com.qq.e.ads.interstitial.InterstitialAD".equals(name)) {
            hookGdtInterstitial(clazz);
            return;
        }
        if ("com.baidu.mobads.sdk.api.RewardVideoAd".equals(name)) { hookBaiduReward(clazz); return; }
        if ("com.baidu.mobads.sdk.api.SplashAd".equals(name)) { hookBaiduSplash(clazz); return; }

        if (name.startsWith("com.bytedance.sdk.openadsdk.")) {
            if (hasMethod(clazz, "showRewardVideoAd")) hookPangleReward(clazz);
            if (hasMethod(clazz, "showSplashAd")) hookPangleSplash(clazz);
        }
    }

    // ---------------------------------------------------------------
    // 穿山甲 (Pangle / CSJ)
    // ---------------------------------------------------------------
    private void hookPangleReward(final Class<?> clazz) {
        captureSetters(clazz, CSJ_REWARD, 1);
        for (final Method m : methodsNamed(clazz, "showRewardVideoAd")) {
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length < 1 || !"android.app.Activity".equals(pt[0].getName())) continue;
            if (!canReplace(m)) { AdBypassLog.i(TAG, "skip unsafe " + m); continue; }
            if (!HOOKED_MEMBERS.add(m)) continue;
            XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                @Override
                protected Object replaceHookedMethod(MethodHookParam param) {
                    try {
                        AdBypassLog.i(TAG, "CSJ showRewardVideoAd intercepted -> grant reward");
                        fireReward(pick(CSJ_REWARD, param.thisObject, lastCsjReward));
                    } catch (Throwable t) { AdBypassLog.e(TAG, "CSJ reward hook", t); }
                    return m.getReturnType() == boolean.class ? Boolean.TRUE : null;
                }
            });
        }
        forceTrue(clazz, "isReady", "isValid", "isAdValid");
    }

    private void hookPangleSplash(final Class<?> clazz) {
        captureSetters(clazz, CSJ_SPLASH, 2);
        for (final Method m : methodsNamed(clazz, "showSplashAd")) {
            if (!canReplace(m)) { AdBypassLog.i(TAG, "skip unsafe " + m); continue; }
            if (!HOOKED_MEMBERS.add(m)) continue;
            XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                @Override
                protected Object replaceHookedMethod(MethodHookParam param) {
                    try {
                        AdBypassLog.i(TAG, "CSJ showSplashAd intercepted -> finish splash");
                        fireSplash(pick(CSJ_SPLASH, param.thisObject, lastCsjSplash));
                    } catch (Throwable t) { AdBypassLog.e(TAG, "CSJ splash hook", t); }
                    return m.getReturnType() == boolean.class ? Boolean.TRUE : null;
                }
            });
        }
    }

    // ---------------------------------------------------------------
    // 优量汇 (GDT)
    // ---------------------------------------------------------------
    private void hookGdtReward(final Class<?> clazz) {
        captureCtors(clazz, GDT_REWARD, 3);
        captureSetters(clazz, GDT_REWARD, 3);

        for (final Method m : methodsNamed(clazz, "loadAD")) {
            if (m.getParameterTypes().length != 0) continue;
            if (!canReplace(m)) continue;
            if (!HOOKED_MEMBERS.add(m)) continue;
            XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                @Override
                protected Object replaceHookedMethod(MethodHookParam param) {
                    try {
                        AdBypassLog.i(TAG, "GDT RewardVideoAD.loadAD -> onADLoad");
                        invokeNoArg(pick(GDT_REWARD, param.thisObject, lastGdtReward), "onADLoad");
                    } catch (Throwable t) { AdBypassLog.e(TAG, "GDT loadAD hook", t); }
                    return null;
                }
            });
        }

        for (final String mn : new String[]{"showAD", "show"}) {
            for (final Method m : methodsNamed(clazz, mn)) {
                if (!canReplace(m)) { AdBypassLog.i(TAG, "skip unsafe " + m); continue; }
                if (!HOOKED_MEMBERS.add(m)) continue;
                XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                    @Override
                    protected Object replaceHookedMethod(MethodHookParam param) {
                        try {
                            AdBypassLog.i(TAG, "GDT reward show intercepted: " + mn);
                            fireReward(pick(GDT_REWARD, param.thisObject, lastGdtReward));
                        } catch (Throwable t) { AdBypassLog.e(TAG, "GDT reward hook", t); }
                        return m.getReturnType() == boolean.class ? Boolean.TRUE : null;
                    }
                });
            }
        }
        forceTrue(clazz, "isValid");
    }

    private void hookGdtSplash(final Class<?> clazz) {
        captureCtors(clazz, GDT_SPLASH, 4);
        captureSetters(clazz, GDT_SPLASH, 4);

        for (final String mn : new String[]{"fetchAndShow", "fetchAd", "show", "loadAD"}) {
            for (final Method m : methodsNamed(clazz, mn)) {
                if (!canReplace(m)) { AdBypassLog.i(TAG, "skip unsafe " + m); continue; }
                if (!HOOKED_MEMBERS.add(m)) continue;
                XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                    @Override
                    protected Object replaceHookedMethod(MethodHookParam param) {
                        try {
                            AdBypassLog.i(TAG, "GDT splash intercepted: " + mn);
                            fireSplash(pick(GDT_SPLASH, param.thisObject, lastGdtSplash));
                        } catch (Throwable t) { AdBypassLog.e(TAG, "GDT splash hook", t); }
                        return m.getReturnType() == boolean.class ? Boolean.TRUE : null;
                    }
                });
            }
        }
        for (final Method m : methodsNamed(clazz, "preLoad")) {
            if (!canReplace(m)) continue;
            if (!HOOKED_MEMBERS.add(m)) continue;
            XposedBridge.hookMethod(m, XC_MethodReplacement.DO_NOTHING);
        }
    }

    private void hookGdtInterstitial(final Class<?> clazz) {
        captureCtors(clazz, GDT_INTER, 5);
        captureSetters(clazz, GDT_INTER, 5);

        for (final String mn : new String[]{"show", "showAsPopupWindow", "showAsPopupWindowAtLocation"}) {
            for (final Method m : methodsNamed(clazz, mn)) {
                if (!canReplace(m)) { AdBypassLog.i(TAG, "skip unsafe " + m); continue; }
                if (!HOOKED_MEMBERS.add(m)) continue;
                XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                    @Override
                    protected Object replaceHookedMethod(MethodHookParam param) {
                        try {
                            AdBypassLog.i(TAG, "GDT interstitial intercepted: " + mn);
                            Object l = pick(GDT_INTER, param.thisObject, lastGdtInter);
                            invokeNoArg(l, "onADShow");
                            invokeNoArg(l, "onADExpose");
                            invokeNoArg(l, "onVideoComplete");
                            invokeNoArg(l, "onADClose");
                        } catch (Throwable t) { AdBypassLog.e(TAG, "GDT interstitial hook", t); }
                        return m.getReturnType() == boolean.class ? Boolean.TRUE : null;
                    }
                });
            }
        }
        for (final String mn : new String[]{"loadAD", "loadFullScreenAD"}) {
            for (final Method m : methodsNamed(clazz, mn)) {
                if (!canReplace(m)) continue;
                if (!HOOKED_MEMBERS.add(m)) continue;
                XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                    @Override
                    protected Object replaceHookedMethod(MethodHookParam param) {
                        try {
                            invokeNoArg(pick(GDT_INTER, param.thisObject, lastGdtInter), "onADLoaded");
                        } catch (Throwable t) { AdBypassLog.e(TAG, "GDT inter load hook", t); }
                        return null;
                    }
                });
            }
        }
    }

    // ---------------------------------------------------------------
    // 百度联盟 (Baidu MobAds)
    // ---------------------------------------------------------------
    private void hookBaiduReward(final Class<?> clazz) {
        captureCtors(clazz, BAIDU_REWARD, 6);
        captureSetters(clazz, BAIDU_REWARD, 6);

        for (final Method m : methodsNamed(clazz, "load")) {
            if (m.getParameterTypes().length != 0) continue;
            if (!canReplace(m)) continue;
            if (!HOOKED_MEMBERS.add(m)) continue;
            XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                @Override
                protected Object replaceHookedMethod(MethodHookParam param) {
                    try {
                        AdBypassLog.i(TAG, "Baidu reward load -> onADLoaded");
                        invokeNoArg(pick(BAIDU_REWARD, param.thisObject, lastBaiduReward), "onADLoaded");
                    } catch (Throwable t) { AdBypassLog.e(TAG, "Baidu load hook", t); }
                    return null;
                }
            });
        }
        for (final Method m : methodsNamed(clazz, "show")) {
            if (m.getParameterTypes().length != 0) continue;
            if (!canReplace(m)) continue;
            if (!HOOKED_MEMBERS.add(m)) continue;
            XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                @Override
                protected Object replaceHookedMethod(MethodHookParam param) {
                    try {
                        AdBypassLog.i(TAG, "Baidu reward show -> grant reward");
                        fireReward(pick(BAIDU_REWARD, param.thisObject, lastBaiduReward));
                    } catch (Throwable t) { AdBypassLog.e(TAG, "Baidu reward hook", t); }
                    return null;
                }
            });
        }
        forceTrue(clazz, "isReady");
    }

    private void hookBaiduSplash(final Class<?> clazz) {
        captureCtors(clazz, BAIDU_SPLASH, 7);
        captureSetters(clazz, BAIDU_SPLASH, 7);

        // 去掉泛化的 "start", 避免误伤非广告生命周期方法
        for (final String mn : new String[]{"loadAndShow", "load", "show", "fetchAd"}) {
            for (final Method m : methodsNamed(clazz, mn)) {
                if (!canReplace(m)) { AdBypassLog.i(TAG, "skip unsafe " + m); continue; }
                if (!HOOKED_MEMBERS.add(m)) continue;
                XposedBridge.hookMethod(m, new XC_MethodReplacement() {
                    @Override
                    protected Object replaceHookedMethod(MethodHookParam param) {
                        try {
                            AdBypassLog.i(TAG, "Baidu splash intercepted: " + mn);
                            fireSplash(pick(BAIDU_SPLASH, param.thisObject, lastBaiduSplash));
                        } catch (Throwable t) { AdBypassLog.e(TAG, "Baidu splash hook", t); }
                        return m.getReturnType() == boolean.class ? Boolean.TRUE : null;
                    }
                });
            }
        }
    }

    // ---------------------------------------------------------------
    // listener 捕获
    // ---------------------------------------------------------------
    private void captureSetters(final Class<?> clazz, final Map<Object, Object> store, final int storeId) {
        for (final String sn : SETTER_NAMES) {
            for (final Method m : methodsNamed(clazz, sn)) {
                if (m.getParameterTypes().length != 1) continue;
                if (!HOOKED_MEMBERS.add(m)) continue;
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            Object arg = param.args[0];
                            if (arg != null && isListenerLike(arg)) {
                                store.put(param.thisObject, arg);
                                rememberLast(storeId, arg);
                                AdBypassLog.i(TAG, "captured listener from setter: " + arg.getClass().getName());
                            }
                        } catch (Throwable t) { AdBypassLog.e(TAG, "setter hook", t); }
                    }
                });
            }
        }
    }

    private void captureCtors(final Class<?> clazz, final Map<Object, Object> store, final int storeId) {
        final Constructor<?>[] ctors;
        try {
            ctors = clazz.getDeclaredConstructors();
        } catch (Throwable t) {
            return;
        }
        for (final Constructor<?> c : ctors) {
            if (!HOOKED_MEMBERS.add(c)) continue;
            XposedBridge.hookMethod(c, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object l = findListener(param.args);
                        if (l != null) {
                            store.put(param.thisObject, l);
                            rememberLast(storeId, l);
                            AdBypassLog.i(TAG, "captured listener from ctor: " + l.getClass().getName());
                        }
                    } catch (Throwable t) { AdBypassLog.e(TAG, "ctor hook", t); }
                }
            });
        }
    }

    private static void rememberLast(int storeId, Object l) {
        switch (storeId) {
            case 1: lastCsjReward = l; break;
            case 2: lastCsjSplash = l; break;
            case 3: lastGdtReward = l; break;
            case 4: lastGdtSplash = l; break;
            case 5: lastGdtInter = l; break;
            case 6: lastBaiduReward = l; break;
            case 7: lastBaiduSplash = l; break;
            default: break;
        }
    }

    private static Object pick(Map<Object, Object> store, Object instance, Object last) {
        try {
            Object l = store.get(instance);
            if (l != null) return l;
        } catch (Throwable t) {
            AdBypassLog.e(TAG, "pick listener", t);
        }
        return last;
    }

    private static Object findListener(Object[] args) {
        if (args == null) return null;
        for (Object a : args) {
            if (a != null && isListenerLike(a)) return a;
        }
        return null;
    }

    /** 匿名内部类类名里没有 Listener, 但实现的接口名有, 因此同时检查接口 */
    private static boolean isListenerLike(Object o) {
        if (o == null) return false;
        Class<?> c = o.getClass();
        for (int depth = 0; c != null && depth < 5; depth++, c = c.getSuperclass()) {
            String n = c.getName();
            if (n.contains("Listener") || n.contains("Callback")) return true;
            try {
                for (Class<?> itf : c.getInterfaces()) {
                    String in = itf.getName();
                    if (in.contains("Listener") || in.contains("Callback")) return true;
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    // ---------------------------------------------------------------
    // 回调触发
    // ---------------------------------------------------------------
    private static void fireReward(Object l) {
        if (l == null) {
            AdBypassLog.i(TAG, "no reward listener captured");
            return;
        }
        AdBypassLog.i(TAG, "fireReward on " + l.getClass().getName());
        invokeNoArg(l, "onAdShow");
        invokeNoArg(l, "onADShow");

        boolean paid = false;
        paid |= invokeSig(l, "onRewardVerify",
                new Class<?>[]{boolean.class, int.class, String.class, int.class, String.class},
                new Object[]{Boolean.TRUE, 1, "reward", 0, ""});
        paid |= invokeSig(l, "onRewardVerify",
                new Class<?>[]{boolean.class, int.class, String.class},
                new Object[]{Boolean.TRUE, 1, "reward"});
        if (!paid) {
            paid = invokeSig(l, "onRewardArrived",
                    new Class<?>[]{boolean.class, int.class, Bundle.class},
                    new Object[]{Boolean.TRUE, 0, null});
        }
        if (!paid) {
            paid = invokeSig(l, "onReward",
                    new Class<?>[]{Map.class},
                    new Object[]{new HashMap<String, Object>()});
        }
        if (!paid) paid = invokeNoArg(l, "onReward");
        if (!paid) paid = invokeNoArg(l, "onVideoDownloadSuccess");
        AdBypassLog.i(TAG, "reward paid callback matched=" + paid);

        invokeNoArg(l, "onVideoComplete");
        invokeNoArg(l, "onSkippedVideo");

        boolean closed = false;
        for (String cn : CLOSE_NAMES) {
            if (invokeNoArg(l, cn)) { closed = true; break; }
        }
        if (!closed) {
            if (!invokeSig(l, "onADClose", new Class<?>[]{boolean.class}, new Object[]{Boolean.FALSE})) {
                invokeSig(l, "onAdClose", new Class<?>[]{boolean.class}, new Object[]{Boolean.FALSE});
            }
        }
    }

    private static void fireSplash(Object l) {
        if (l == null) {
            AdBypassLog.i(TAG, "no splash listener captured");
            return;
        }
        AdBypassLog.i(TAG, "fireSplash on " + l.getClass().getName());
        for (String n : SPLASH_SHOW_NAMES) invokeNoArg(l, n);
        for (String n : SPLASH_DONE_NAMES) invokeNoArg(l, n);
    }

    private static boolean invokeNoArg(Object l, String name) {
        if (l == null) return false;
        boolean ok = false;
        try {
            for (Method m : l.getClass().getMethods()) {
                if (!m.getName().equals(name)) continue;
                if (m.getParameterTypes().length != 0) continue;
                if (invoke(m, l)) ok = true;
            }
        } catch (Throwable t) {
            AdBypassLog.e(TAG, "invokeNoArg " + name, t);
        }
        return ok;
    }

    private static boolean invokeSig(Object l, String name, Class<?>[] sig, Object[] args) {
        if (l == null) return false;
        try {
            Method m = l.getClass().getMethod(name, sig);
            return invoke(m, l, args);
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean invoke(Method m, Object target, Object... args) {
        try {
            m.setAccessible(true);
            m.invoke(target, args);
            AdBypassLog.i(TAG, "  callback " + m.getName() + " ok");
            return true;
        } catch (Throwable t) {
            AdBypassLog.i(TAG, "  callback " + m.getName() + " failed: " + t);
            return false;
        }
    }

    // ---------------------------------------------------------------
    // 杂项
    // ---------------------------------------------------------------
    private void forceTrue(Class<?> clazz, String... names) {
        for (String n : names) {
            for (Method m : methodsNamed(clazz, n)) {
                if (m.getReturnType() != boolean.class) continue;
                if (m.getParameterTypes().length != 0) continue;
                if (!HOOKED_MEMBERS.add(m)) continue;
                XposedBridge.hookMethod(m, XC_MethodReplacement.returnConstant(Boolean.TRUE));
            }
        }
    }

    private static boolean hasMethod(Class<?> clazz, String name) {
        for (Method m : clazz.getMethods()) {
            if (m.getName().equals(name)) return true;
        }
        return false;
    }

    private static List<Method> methodsNamed(Class<?> clazz, String name) {
        List<Method> out = new ArrayList<Method>();
        try {
            for (Method m : clazz.getMethods()) {
                if (m.getName().equals(name)) out.add(m);
            }
        } catch (Throwable t) {
            AdBypassLog.e(TAG, "methodsNamed " + name, t);
        }
        return out;
    }
}
