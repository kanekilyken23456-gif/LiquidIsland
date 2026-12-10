# Настройки хранятся через kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-keep,includedescriptorclasses class com.dynamic.island.data.**$$serializer { *; }
-keepclassmembers class com.dynamic.island.data.** {
    *** Companion;
}
-keepclasseswithmembers class com.dynamic.island.data.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# LSPosed module: loaded by reflection from assets/xposed_init inside the System UI process, so the
# class names must survive shrinking/renaming. The Xposed API itself is compile-only (provided by LSPosed).
-keep class com.dynamic.island.xposed.** { *; }
-dontwarn de.robv.android.xposed.**
