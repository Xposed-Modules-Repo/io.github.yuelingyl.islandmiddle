package com.soul.islandmiddle

import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.lang.reflect.Field
import java.lang.reflect.Modifier

class HookEntry : IXposedHookLoadPackage {

    companion object {
        private const val FAKE_PROP = "ro.build.characteristics.island_middle_off"
        private const val ISLAND_ANIM_CONTROLLER =
            "com.android.systemui.statusbar.notification.DynamicIslandWindowAnimController"
        private val FORCE_ON_LOAD = setOf(
            "miui.systemui.util.CommonUtils",
            "miui.systemui.dynamicisland.DynamicIslandUtils",
            "miuix.os.Build",
            "miui.os.Build",
            "com.miui.utils.configs.MiuiConfigs"
        )
        private val BOOL_FALSE = mapOf(
            "miui.systemui.util.CommonUtils" to listOf("IS_TABLET", "USING_LARGE_SCREEN"),
            "miuix.os.Build" to listOf("IS_TABLET"),
            "miui.os.Build" to listOf("IS_TABLET"),
            "com.miui.utils.configs.MiuiConfigs" to listOf("IS_PAD")
        )
        // 折叠屏模式需要为 true 的字段（手机模式强制 false）
        private val FOLD_FIELDS = mapOf(
            "com.miui.utils.configs.MiuiConfigs" to listOf("IS_FOLD"),
            "miuix.os.Build" to listOf("IS_FOLD_INSIDE", "IS_FOLDABLE"),
            "miui.os.Build" to listOf("IS_FOLD", "IS_FOLD_INSIDE", "IS_FOLDABLE")
        )
        // MIUI 折叠屏判定依据（注意 muilt 是 MIUI 的历史拼写错误）：
        //   MiuiConfigs.IS_FOLD      <- persist.sys.muiltdisplay_type == 2
        //   miuix.os.Build.IS_FOLD_INSIDE <- persist.sys.multi_display_type & 0xf == 3
        private const val PROP_MUILT_DISPLAY = "persist.sys.muiltdisplay_type"
        private const val PROP_MULTI_DISPLAY = "persist.sys.multi_display_type"
        private const val FOLD_DISPLAY_TYPE = 2
        private const val FOLD_MULTI_DISPLAY_TYPE = 0x13
        private const val MODE_FOLD = "fold"
        private var foldMode = false
        private val HOOKED = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        if (lpparam.packageName != "com.android.systemui") return

        val xPrefs = XSharedPreferences("io.github.yuelingyl.islandmiddle", "config")
        xPrefs.reload()
        if (!xPrefs.getBoolean("enabled", true)) {
            XposedBridge.log("IslandMiddle: disabled by user, skip")
            return
        }

        foldMode = xPrefs.getString("device_mode", "phone") == MODE_FOLD
        XposedBridge.log("IslandMiddle: device mode = ${if (foldMode) "fold" else "phone"}")

        hookSystemPropertiesGet(String::class.java)
        hookSystemPropertiesGet(String::class.java, String::class.java)
        hookFoldProp()
        hookScaleClamp()

        XposedHelpers.findAndHookMethod(
            "android.app.Application",
            lpparam.classLoader,
            "attach",
            android.content.Context::class.java,
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    forceAll(lpparam.classLoader)
                    forceAll(HookEntry::class.java.classLoader)
                    forceAll(ClassLoader.getSystemClassLoader())
                    try {
                        val ctx = param.args[0] as android.content.Context
                        forceAll(ctx.classLoader)
                    } catch (_: Throwable) {
                    }
                    for (cl in listOf(lpparam.classLoader, HookEntry::class.java.classLoader, ClassLoader.getSystemClassLoader())) {
                        try {
                            val c = XposedHelpers.findClass(ISLAND_ANIM_CONTROLLER, cl)
                            patchIslandAnim(c)
                        } catch (_: Throwable) {
                        }
                    }
                }
            }
        )

        val afterLoad = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val name = param.args[0] as? String ?: return
                if (name !in FORCE_ON_LOAD) return
                val clazz = param.result as? Class<*> ?: return
                patchClass(clazz)
            }
        }
        try {
            XposedHelpers.findAndHookMethod(
                ClassLoader::class.java,
                "loadClass",
                String::class.java,
                afterLoad
            )
        } catch (t: Throwable) {
            XposedBridge.log("IslandMiddle: loadClass(String) hook skip: $t")
        }
        try {
            XposedHelpers.findAndHookMethod(
                ClassLoader::class.java,
                "loadClass",
                String::class.java,
                Boolean::class.javaPrimitiveType,
                afterLoad
            )
        } catch (t: Throwable) {
            XposedBridge.log("IslandMiddle: loadClass(String,boolean) hook skip: $t")
        }

        XposedBridge.log("IslandMiddle: hooks installed for com.android.systemui")
    }

    // 大岛转小窗动画会把非法 scale（负值 / NaN / Inf）传给
    // SurfaceControl.Transaction.setScale，framework 对 scale <= 0 直接抛
    // IllegalArgumentException，导致 SystemUI 崩溃。
    //
    // 之前在动画方法边界吞掉该异常；负 scale 那一帧被整段跳过，于是出现
    // 「变形 / 卡在中间态」。现在改为在 setScale 调用前只修正非法参数并放行，
    // 让每一帧的 scale 都能正常应用，动画状态机也能走完。
    private fun patchIslandAnim(clazz: Class<*>) {
        val key = clazz.name + "#anim"
        if (!HOOKED.add(key)) return
        val targets = clazz.declaredMethods.filter {
            it.name == "freeformAnimDoing" || it.name.startsWith("access\$freeformAnimDoing")
        }
        for (m in targets) {
            try {
                XposedBridge.hookMethod(m, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val t = param.throwable ?: return
                        if (t !is IllegalArgumentException) return
                        val msg = t.message ?: ""
                        if (!msg.contains("scale", ignoreCase = true)) return
                        XposedBridge.log("IslandMiddle: swallowed '${msg}' in ${param.method.name}")
                        val ret = (param.method as? java.lang.reflect.Method)?.returnType
                        param.result = when (ret) {
                            java.lang.Boolean.TYPE -> false
                            java.lang.Integer.TYPE -> 0
                            java.lang.Long.TYPE -> 0L
                            else -> null
                        }
                    }
                })
                XposedBridge.log("IslandMiddle: hooked ${clazz.simpleName}.${m.name} swallow")
            } catch (t: Throwable) {
                XposedBridge.log("IslandMiddle: hook ${m.name} failed: $t")
            }
        }
        if (targets.isEmpty()) {
            XposedBridge.log("IslandMiddle: no freeformAnimDoing in ${clazz.name}: ${clazz.declaredMethods.map { it.name }}")
        }
    }

    private fun hookScaleClamp() {
        try {
            val txn = XposedHelpers.findClass("android.view.SurfaceControl\$Transaction", null)
            val methods = txn.declaredMethods.filter { it.name == "setScale" }
            XposedBridge.log("IslandMiddle: setScale methods: ${methods.map { it.toString() }}")
            val unhooks = XposedBridge.hookAllMethods(txn, "setScale", object : XC_MethodHook() {
                private var logged = false
                private var stackLogged = false
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!logged) {
                        logged = true
                        XposedBridge.log("IslandMiddle: setScale hooked, first call: ${param.method} args=${param.args.map { it?.let { a -> "${a.javaClass.simpleName}=$a" } ?: "null" }}")
                    }
                    // setScale 签名为 setScale(SurfaceControl, sx, sy[, pivotX, pivotY])。
                    // 只处理前两个数值参数（真正的 sx/sy）；后面的 pivot 合法时可为 0 或负数，
                    // 绝不能动，否则会挪动缩放中心。
                    val scaleIdx = param.args.indices
                        .filter { i -> param.args[i] is Float || param.args[i] is Double }
                        .take(2)
                    if (scaleIdx.isEmpty()) return
                    var fixed = false
                    for (i in scaleIdx) {
                        val a = param.args[i]
                        val raw: Float = if (a is Double) a.toFloat() else a as Float
                        if (raw.isFinite() && raw > 0f) continue
                        // 实机栈证实：非法值来自 MiuiDecorationDot.updateCaptionContainerSurface，
                        // 小窗打开动画在进度 scale=0 的首帧用「值/进度」算出 NaN/Inf。该帧装饰
                        // 本应处于动画起点（不可见），故兜成极小正数：不能用 1.0（会在起点
                        // 让装饰点全尺寸闪现），也不能用 0（framework 对 scale<=0 抛异常）。
                        val replacement = if (raw.isFinite())
                            kotlin.math.abs(raw).coerceIn(0.01f, 1000f)
                        else
                            0.01f
                        param.args[i] = if (a is Double) replacement.toDouble() else replacement
                        fixed = true
                        if (!stackLogged) {
                            stackLogged = true
                            val surface = param.args.firstOrNull()?.toString() ?: "?"
                            val st = Thread.currentThread().stackTrace
                            XposedBridge.log("IslandMiddle: setScale fixed surface=$surface ${param.method}[$i]=$raw -> $replacement\n" +
                                st.joinToString("\n") { "    $it" })
                        }
                    }
                    // 关键：不设置 param.result，原方法照常执行，scale 每帧都得到应用。
                }
            })
            XposedBridge.log("IslandMiddle: hooked SurfaceControl.Transaction.setScale clamp, unhooks=${unhooks.size}")
        } catch (t: Throwable) {
            XposedBridge.log("IslandMiddle: hook setScale failed: $t")
        }
    }

    private fun hookFoldProp() {
        if (!foldMode) return
        try {
            XposedHelpers.findAndHookMethod(
                "android.os.SystemProperties",
                null,
                "getInt",
                String::class.java,
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        when (param.args[0]) {
                            PROP_MUILT_DISPLAY -> param.result = FOLD_DISPLAY_TYPE
                            PROP_MULTI_DISPLAY -> param.result = FOLD_MULTI_DISPLAY_TYPE
                        }
                    }
                }
            )
            XposedBridge.log("IslandMiddle: fold props faked (muilt=2, multi=0x13)")
        } catch (t: Throwable) {
            XposedBridge.log("IslandMiddle: hook fold props failed: $t")
        }
    }

    private fun hookSystemPropertiesGet(vararg paramTypes: Class<*>) {
        XposedHelpers.findAndHookMethod(
            "android.os.SystemProperties",
            null,
            "get",
            *paramTypes,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (param.args[0] == "ro.build.characteristics") {
                        param.args[0] = FAKE_PROP
                    }
                }
            }
        )
    }

    private fun forceAll(cl: ClassLoader?) {
        if (cl == null) return
        for (name in FORCE_ON_LOAD) {
            try {
                val clazz = XposedHelpers.findClass(name, cl)
                patchClass(clazz)
            } catch (_: Throwable) {
            }
        }
    }

    private fun patchClass(clazz: Class<*>) {
        forceBoolFields(clazz)
        if (foldMode) forceFoldFields(clazz)
        hookTabletGetters(clazz)
    }

    private fun hookTabletGetters(clazz: Class<*>) {
        val key = clazz.name + "#patched"
        if (!HOOKED.add(key)) return

        // 插件岛逻辑几乎都走 CommonUtils.INSTANCE.getIS_TABLET()
        if (clazz.name == "miui.systemui.util.CommonUtils") {
            try {
                XposedHelpers.findAndHookMethod(
                    clazz,
                    "getIS_TABLET",
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (param.result == true) param.result = false
                        }
                    }
                )
                XposedBridge.log("IslandMiddle: hooked CommonUtils.getIS_TABLET -> false")
            } catch (t: Throwable) {
                XposedBridge.log("IslandMiddle: hook getIS_TABLET failed: $t")
            }
            try {
                XposedHelpers.findAndHookMethod(
                    clazz,
                    "getForceVertical",
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (param.result == true) param.result = false
                        }
                    }
                )
            } catch (_: Throwable) {
            }
        }

        // isDynamicIslandPadNoPropOnce = getIS_TABLET() && ...
        if (clazz.name == "miui.systemui.dynamicisland.DynamicIslandUtils") {
            try {
                val m = clazz.declaredMethods.firstOrNull {
                    it.name == "isDynamicIslandPadNoPropOnce" && it.parameterTypes.size == 1
                }
                if (m != null) {
                    XposedHelpers.findAndHookMethod(
                        clazz,
                        "isDynamicIslandPadNoPropOnce",
                        m.parameterTypes[0],
                        object : XC_MethodHook() {
                            override fun afterHookedMethod(param: MethodHookParam) {
                                if (param.result == true) param.result = false
                            }
                        }
                    )
                    XposedBridge.log("IslandMiddle: hooked isDynamicIslandPadNoPropOnce -> false")
                }
            } catch (t: Throwable) {
                XposedBridge.log("IslandMiddle: hook padNoPropOnce failed: $t")
            }
        }
    }

    private fun forceBoolFields(clazz: Class<*>) {
        val names = BOOL_FALSE[clazz.name] ?: return
        for (n in names) {
            forceField(clazz, n, false)
        }
    }

    private fun forceFoldFields(clazz: Class<*>) {
        val names = FOLD_FIELDS[clazz.name] ?: return
        for (n in names) {
            forceField(clazz, n, true)
        }
    }

    private fun forceField(clazz: Class<*>, name: String, value: Boolean) {
        val field: Field = try {
            clazz.getDeclaredField(name)
        } catch (_: NoSuchFieldException) {
            return
        }
        field.isAccessible = true
        val cur = try {
            field.getBoolean(null)
        } catch (_: Throwable) {
            return
        }
        if (cur == value) return

        // 去掉 final 后再 set（部分系统可用）
        try {
            val modifiersField = Field::class.java.getDeclaredField("modifiers")
            modifiersField.isAccessible = true
            modifiersField.setInt(field, field.modifiers and Modifier.FINAL.inv())
        } catch (_: Throwable) {
        }
        try {
            field.setBoolean(null, value)
            if (field.getBoolean(null) == value) {
                XposedBridge.log("IslandMiddle: ${clazz.name}.$name forced $value via Field")
                return
            }
        } catch (_: Throwable) {
        }

        // XposedHelpers / Unsafe
        try {
            val unsafe = XposedHelpers.getStaticObjectField(
                Class.forName("sun.misc.Unsafe"),
                "theUnsafe"
            )
            val offset = XposedHelpers.callMethod(unsafe, "objectFieldOffset", field) as Long
            XposedHelpers.callMethod(unsafe, "putBoolean", null, offset, value)
            val now = try {
                field.getBoolean(null)
            } catch (_: Throwable) {
                value
            }
            if (now == value) {
                XposedBridge.log("IslandMiddle: ${clazz.name}.$name forced $value via Unsafe")
                return
            }
        } catch (t: Throwable) {
            XposedBridge.log("IslandMiddle: ${clazz.name}.$name unsafe failed: $t")
        }

        try {
            val unsafeClass = Class.forName("sun.misc.Unsafe")
            val theUnsafe = unsafeClass.getDeclaredField("theUnsafe")
            theUnsafe.isAccessible = true
            val unsafe = theUnsafe.get(null)
            val offset = unsafeClass
                .getMethod("objectFieldOffset", Field::class.java)
                .invoke(unsafe, field) as Long
            unsafeClass
                .getMethod(
                    "putBoolean",
                    Any::class.java,
                    Long::class.javaPrimitiveType,
                    Boolean::class.javaPrimitiveType
                )
                .invoke(unsafe, null, offset, value)
            XposedBridge.log("IslandMiddle: ${clazz.name}.$name forced $value via raw Unsafe")
        } catch (t: Throwable) {
            XposedBridge.log("IslandMiddle: ${clazz.name}.$name force failed: $t")
        }
    }
}
