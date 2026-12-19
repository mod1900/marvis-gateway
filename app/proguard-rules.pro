# 保留 R8 压缩/裁剪，关闭耗时的高级优化，避免低内存构建环境长时间停滞。
-dontoptimize
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
-keep class fi.iki.elonen.** { *; }
-keep class app.marvis.gateway.data.** { *; }
-keepclassmembers class app.marvis.gateway.data.** {
    *** Companion;
}
-keepattributes *Annotation*,InnerClasses,Signature,EnclosingMethod
