package app.xiaobuswipe;

import android.view.View;
import android.view.ViewGroup;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * 为「已在模块里配置手势的按键」屏蔽小布原生「键盘手写」。
 *
 * <p>背景：小布 1.10.24 起自带「键盘手写」——开启后从键盘任意位置起笔都会进入手写层
 * （HwSurfaceView 覆盖在键盘之上），模块的滑动快捷因此收不到触摸。原生在每次手写起笔
 * （ACTION_DOWN）时用起笔坐标调用 {@code HwSurfaceView.setKbWriteForbid} 注入的谓词：
 * 返回 true 表示「放弃本次手写」，触摸会透传给下层键盘（退格、光标等原生优先规则就是这样）。
 *
 * <p>做法：包装该谓词。若起笔点落在「模块已配置手势的按键」（该键任一方向有动作，含
 * 「禁用下滑」）上，直接返回 true —— 不触发手写，触摸透传到底层键盘，模块的手势拦截与
 * 四方向滑动照常工作；其余按键交还原谓词，小布原生手写在未配置的按键上保持原样。
 *
 * <p>例外：小布键盘手写笔迹尚未消失期间（引擎 {@code AsaDrawEngine.onDown} 已落笔且尚未
 * {@code clearAll}），原本被屏蔽的按键解除屏蔽——谓词直接沿用原生结果，让用户可以在这些
 * 键上接着起笔续写；此时 MainHook 依据 {@link #isInkPresent()} 同步屏蔽模块手势，避免同一
 * 手势同时触发手写与模块动作。笔迹被清空后恢复对已配置按键的屏蔽。
 *
 * <p>同时用线程内的调用深度标记 {@code HwSurfaceView.onTouchEvent} 正在执行的过程，
 * 让 MainHook 忽略「手写进行中，原生把触摸转发给键盘视图」的那条事件流，避免模块手势
 * 与原生手写同时触发。
 */
final class HandwritingForbidGate {
    interface Logger {
        void info(String message);
        void error(String message, Throwable throwable);
    }

    interface ConfigSource {
        Config current();
    }

    interface KeyboardSource {
        View currentKeyboard();
    }

    private final Logger logger;
    private final ConfigSource configSource;
    private final KeyboardSource keyboardSource;
    private final KeyResolver keyResolver;

    /** HwSurfaceView.onTouchEvent 调用栈深度（线程内）。 */
    private final ThreadLocal<Integer> nativeTouchDepth = new ThreadLocal<>();
    /** 当前正在处理触摸的手写层（用于坐标换算与笔迹存在判定）。 */
    private volatile WeakReference<View> surfaceRef = new WeakReference<>(null);
    private volatile Class<?> cachedPredicateClass;
    private volatile Method cachedPredicateInvoke;
    private volatile Class<?> cachedEngineFieldOwner;
    private volatile Field cachedEngineField;
    private volatile Object inkEngine;
    private volatile boolean inkActive;
    private volatile boolean originalFailureLogged;

    HandwritingForbidGate(Logger logger, ConfigSource configSource,
                          KeyboardSource keyboardSource, KeyResolver keyResolver) {
        this.logger = logger;
        this.configSource = configSource;
        this.keyboardSource = keyboardSource;
        this.keyResolver = keyResolver;
    }

    // ==================== 手写层触摸深度 ====================

    boolean isNativeTouchDispatch() {
        Integer depth = nativeTouchDepth.get();
        return depth != null && depth > 0;
    }

    void beginNativeTouch(View surface) {
        if (surface != null) surfaceRef = new WeakReference<>(surface);
        Integer depth = nativeTouchDepth.get();
        nativeTouchDepth.set(depth == null ? 1 : depth + 1);
    }

    void endNativeTouch() {
        Integer depth = nativeTouchDepth.get();
        if (depth == null || depth <= 1) nativeTouchDepth.remove();
        else nativeTouchDepth.set(depth - 1);
    }

    // ==================== 笔迹存在判定 ====================

    /**
     * 手写笔迹当前是否仍存在。状态由小布手写引擎的绘制/清空 hook 驱动：
     * {@code AsaDrawEngine.onDown} 开始落笔 → 有笔迹；{@code AsaDrawEngine.clearAll}
     * 清空画布（抬笔后约 0.6s 淡出结束，或候选提交/收起手写层）→ 笔迹消失。
     * 手写层已解绑引擎（t 为空）或换了新引擎时，旧状态视为失效。
     */
    boolean isInkPresent() {
        if (!inkActive) return false;
        View surface = surfaceRef.get();
        if (surface == null) {
            resetInk();
            return false;
        }
        Object engine = drawEngineOf(surface);
        if (engine == null || (inkEngine != null && inkEngine != engine)) {
            resetInk();
            return false;
        }
        return true;
    }

    /** 手写引擎落笔（AsaDrawEngine.onDown）时调用：标记笔迹进入存在期。 */
    void markInkStarted(Object engine) {
        if (engine == null) return;
        View surface = surfaceRef.get();
        if (surface == null) return;
        if (drawEngineOf(surface) != engine) return;
        if (inkActive && inkEngine == engine) return;
        inkEngine = engine;
        inkActive = true;
        logger.info("handwrite forbid: ink present, configured keys unblocked");
    }

    /** 手写引擎清空（AsaDrawEngine.clearAll）时调用：标记笔迹存在期结束。 */
    void markInkCleared(Object engine) {
        if (engine == null) return;
        if (!inkActive) return;
        if (inkEngine != null && inkEngine != engine) return;
        resetInk();
        logger.info("handwrite forbid: ink cleared, configured keys blocked again");
    }

    private void resetInk() {
        inkActive = false;
        inkEngine = null;
    }

    private Object drawEngineOf(View surface) {
        try {
            Class<?> owner = surface.getClass();
            Field field = cachedEngineField;
            if (field == null || cachedEngineFieldOwner != owner) {
                Field resolved = resolveEngineField(owner);
                if (resolved == null) return null;
                field = resolved;
                cachedEngineField = field;
                cachedEngineFieldOwner = owner;
            }
            return field.get(surface);
        } catch (Throwable throwable) {
            return null;
        }
    }

    private static Field resolveEngineField(Class<?> surfaceClass) {
        for (Field candidate : surfaceClass.getDeclaredFields()) {
            Class<?> type = candidate.getType();
            if (type != null
                    && "com.asa.paintview.widget.AsaDrawEngine".equals(type.getName())) {
                candidate.setAccessible(true);
                return candidate;
            }
        }
        try {
            Field named = surfaceClass.getDeclaredField("t");
            named.setAccessible(true);
            return named;
        } catch (Throwable ignored) {
            return null;
        }
    }

    // ==================== 谓词包装 ====================

    boolean isGateProxy(Object candidate) {
        if (candidate == null) return false;
        if (!Proxy.isProxyClass(candidate.getClass())) return false;
        try {
            return Proxy.getInvocationHandler(candidate) instanceof ForbidPredicate;
        } catch (Throwable ignored) {
            return false;
        }
    }

    Object wrapForbidPredicate(Object original, Class<?> functionInterface) {
        if (original == null || functionInterface == null || !functionInterface.isInterface()) {
            return null;
        }
        if (isGateProxy(original)) return original;
        try {
            return Proxy.newProxyInstance(functionInterface.getClassLoader(),
                    new Class<?>[]{functionInterface}, new ForbidPredicate(original));
        } catch (Throwable throwable) {
            logger.error("handwrite forbid: wrap predicate failed", throwable);
            return null;
        }
    }

    /**
     * 是否放弃本次手写（true = 触摸透传给键盘）。
     * 命中「已配置手势的按键」→ true；否则沿用原生谓词结果。
     */
    private boolean shouldForbid(Object original, float x, float y) {
        if (isInkPresent()) {
            // 笔迹仍存在：解除对已配置手势按键的屏蔽，允许在这些键上接着起笔续写；
            // MainHook 同时依据 isInkPresent() 屏蔽模块手势，避免手写与手势同时触发。
            return invokeOriginal(original, x, y);
        }
        try {
            if (isConfiguredKeyAt(x, y)) return true;
        } catch (Throwable throwable) {
            if (!originalFailureLogged) {
                originalFailureLogged = true;
                logger.error("handwrite forbid: hit test failed", throwable);
            }
        }
        return invokeOriginal(original, x, y);
    }

    private boolean invokeOriginal(Object original, float x, float y) {
        if (original == null) return false;
        try {
            Method invoke = predicateInvoke(original.getClass());
            Object result = invoke.invoke(original, Float.valueOf(x), Float.valueOf(y));
            return result instanceof Boolean && (Boolean) result;
        } catch (Throwable throwable) {
            if (!originalFailureLogged) {
                originalFailureLogged = true;
                logger.error("handwrite forbid: original predicate failed", throwable);
            }
            return false;
        }
    }

    private Method predicateInvoke(Class<?> type) throws NoSuchMethodException {
        Class<?> cached = cachedPredicateClass;
        if (cached == type) {
            Method method = cachedPredicateInvoke;
            if (method != null) return method;
        }
        Method method = type.getMethod("invoke", Object.class, Object.class);
        method.setAccessible(true);
        cachedPredicateClass = type;
        cachedPredicateInvoke = method;
        return method;
    }

    // ==================== 按键命中测试 ====================

    /** 起笔坐标（手写层局部坐标）是否落在「模块已配置手势的按键」上。 */
    private boolean isConfiguredKeyAt(float x, float y) {
        Config config = configSource.current();
        if (config == null || !config.hasAnyConfiguredKey()) return false;
        View surface = surfaceRef.get();
        if (surface == null) return false;
        View keyboard = resolveKeyboard(surface);
        if (keyboard == null) return false;
        int[] surfaceLoc = new int[2];
        int[] keyboardLoc = new int[2];
        try {
            surface.getLocationOnScreen(surfaceLoc);
            keyboard.getLocationOnScreen(keyboardLoc);
        } catch (Throwable ignored) {
            return false;
        }
        float kx = surfaceLoc[0] + x - keyboardLoc[0];
        float ky = surfaceLoc[1] + y - keyboardLoc[1];
        boolean t9 = KeyboardRuntimeState.from(keyboard, KeyResolver.keyboardTypeName(keyboard)).mode
                == KeyboardRuntimeState.Mode.T9;
        KeyInfo info = keyResolver.keyAtPoint(keyboard, kx, ky, t9);
        return info != null && config.isKeyConfigured(info.key);
    }

    private View resolveKeyboard(View surface) {
        View keyboard = keyboardSource.currentKeyboard();
        if (keyboard != null && keyboard.isAttachedToWindow()) return keyboard;
        try {
            return findKeyboardView(surface.getRootView());
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static View findKeyboardView(View view) {
        if (view == null) return null;
        if (KeyboardCompat.findKeyboardBase(view.getClass()) != null) return view;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = findKeyboardView(group.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    // ==================== 谓词代理 ====================

    private final class ForbidPredicate implements InvocationHandler {
        private final Object original;

        ForbidPredicate(Object original) {
            this.original = original;
        }

        @Override public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if ("invoke".equals(name)) {
                if (args == null || args.length != 2
                        || !(args[0] instanceof Number) || !(args[1] instanceof Number)) {
                    return Boolean.FALSE;
                }
                float x = ((Number) args[0]).floatValue();
                float y = ((Number) args[1]).floatValue();
                return Boolean.valueOf(shouldForbid(original, x, y));
            }
            if ("equals".equals(name)) {
                return args != null && args.length == 1 && proxy == args[0];
            }
            if ("hashCode".equals(name)) return System.identityHashCode(proxy);
            if ("toString".equals(name)) return "XiaoBuSwipeHandwriteForbid";
            return null;
        }
    }
}
