package com.junjun.sideback;

import android.content.Context;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import io.github.libxposed.api.XposedInterface;

/**
 * ColorOS 17 侧滑返回 hook（libxposed 新版 API）。
 *
 * <p>入口是 {@code com.oplus.systemui.navigationbar.gesture.sidegesture.SideGestureDetector
 * #onMotionEventImpl}：所有贴边滑动都会经过这里。指示器由模块自己绘制，
 * 因此不依赖 {@code SideGestureNavView} 是否可见。</p>
 */
final class BackFxHook {

    private static final String TAG = "SideBackFx";
    private static final String CLS_DETECTOR =
            "com.oplus.systemui.navigationbar.gesture.sidegesture.SideGestureDetector";
    private static final String CLS_NAV_VIEW =
            "com.oplus.systemui.navigationbar.gesture.sidegesture.view.SideGestureNavView";

    private final XposedInterface xp;
    private final ClassLoader cl;

    BackFxHook(XposedInterface xp, ClassLoader cl) {
        this.xp = xp;
        this.cl = cl;
    }

    /**
     * 上一次已知的配置。绘制路径（onDraw）只读它，绝不在渲染线程上发起跨进程查询。
     *
     * <p>颜色和背景样式直接画在 {@code SideGestureNavView} 自己的 canvas 上（导航条那条窗口），
     * 所以这里的判断结果会直接影响用户看到的画面：查错了，用户看到的就是「样式没了」。
     */
    private volatile BackFxConfig cachedConfig;

    /**
     * 最近一次刷新失败的时间。ColorOS 拒绝 provider 冷启动期间（应用进程被杀或开机后没进过），
     * 每 700ms 一次失败查询就是每 700ms 一次的启动请求——日志里 SystemUI 会连着刷
     * {@code prevent start ... by contentprovider}。失败后拉开重试间隔，同时在标志位翻转时立刻重试。
     */
    private long lastQueryAt;
    private long lastQueryFailedAt;
    private boolean lastKnownEnabled;

    /** 失败后的最短重试间隔。 */
    private static final long RETRY_AFTER_FAILURE_MS = 10_000L;

    /**
     * 读配置，带退避。
     *
     * @param force 已知 provider 已恢复（例如应用刚启动）时立刻重试
     */
    private BackFxConfig config(Context ctx, boolean force) {
        long now = SystemClock.elapsedRealtime();
        BackFxConfig current = cachedConfig;
        if (!force && current != null && now - lastQueryAt < 700L) {
            return current;
        }
        // 刚失败过，且没有明确的「可能已恢复」信号：先不发请求，沿用上一次的结论。
        if (!force && lastQueryFailedAt > 0 && now - lastQueryFailedAt < RETRY_AFTER_FAILURE_MS) {
            return current;
        }
        lastQueryAt = now;
        BackFxConfig fresh = BackFxConfig.fetch(ctx);
        if (fresh == null) {
            // 连快照都没有：说明这台机器上还没有任何可用的配置。
            lastQueryFailedAt = now;
            return current;
        }
        lastQueryFailedAt = 0L;
        if (cachedConfig == null || fresh.enabled != lastKnownEnabled) {
            cachedConfig = fresh;
            lastKnownEnabled = fresh.enabled;
            xp.log(Log.INFO, TAG, "config: enabled=" + fresh.enabled);
        }
        return cachedConfig;
    }

    void install() throws Throwable {
        Class<?> detector = Class.forName(CLS_DETECTOR, false, cl);
        int count = 0;
        for (Method method : detector.getDeclaredMethods()) {
            if (!"onMotionEventImpl".equals(method.getName())
                    || method.getParameterTypes().length < 1
                    || !MotionEvent.class.isAssignableFrom(method.getParameterTypes()[0])) {
                continue;
            }
            try {
                xp.hook(method).intercept(chain -> {
                    Object result = chain.proceed();
                    dispatch(chain);
                    return result;
                });
                count++;
            } catch (Throwable t) {
                xp.log(Log.ERROR, TAG, "hook failed: " + method, t);
            }
        }
        xp.log(Log.INFO, TAG, "hooked SideGestureDetector.onMotionEventImpl x" + count);

        // 若系统以后开始绘制原生指示器，开启自定义样式时把它吞掉，避免两个图标叠加。
        try {
            Class<?> navView = Class.forName(CLS_NAV_VIEW, false, cl);
            for (Method method : navView.getDeclaredMethods()) {
                if (!"onDraw".equals(method.getName())) {
                    continue;
                }
                xp.hook(method).intercept(chain -> {
                    try {
                        View view = (View) chain.getThisObject();
                        if (view != null && !view.isShown()) {
                            // 不可见的导航条本身就不画，这里顺便把被拒绝的查询一起省掉。
                            return view.isInEditMode() ? chain.proceed() : null;
                        }
                        Context ctx = view == null ? null : view.getContext();
                        if (ctx == null) {
                            return chain.proceed();
                        }
                        BackFxConfig cfg = config(ctx, false);
                        if (cfg != null && cfg.enabled) {
                            return null;
                        }
                    } catch (Throwable ignored) {
                    }
                    return chain.proceed();
                });
            }
        } catch (Throwable ignored) {
        }
    }

    private void dispatch(XposedInterface.Chain chain) {
        try {
            MotionEvent event = (MotionEvent) chain.getArg(0);
            Object self = chain.getThisObject();
            Field field = self.getClass().getDeclaredField("mContext");
            field.setAccessible(true);
            Context ctx = (Context) field.get(self);
            if (ctx != null && event != null) {
                // 手势路径由用户触发，频率是「一次触摸若干次」，强制刷新一次是划算的：
                // 用户在设置页刚改完、或者应用刚被打开时，这里能第一时间拿到新配置。
                config(ctx, true);
                BackFxOverlay.get(ctx).onMotionEvent(event, ctx);
            }
        } catch (Throwable t) {
            xp.log(Log.ERROR, TAG, "dispatch failed", t);
        }
    }
}
