# 保护 Xposed 入口类不被混淆
-keep class com.android.camera.overlay.fix.HookMain { *; }

# 保护 Xposed 框架 API 不被混淆
-keep class de.robv.android.xposed.** { *; }

# 如果用到了反射，保护相关方法
-keepattributes *Annotation*