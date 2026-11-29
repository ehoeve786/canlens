# R8 rules for the release build. The libraries bring their own rules (AndroidX, Compose, CameraX, ML Kit,
# coroutines); these cover what they don't.

# zstd-jni: its native code finds Java classes, fields and methods by name.
-keep class com.github.luben.zstd.** { *; }
-dontwarn com.github.luben.zstd.**

# commons-compress refers to optional codecs (Brotli, XZ, LZMA, Zstd via other libraries) and to OSGi; only bzip2 is used.
-dontwarn org.brotli.dec.**
-dontwarn org.tukaani.xz.**
-dontwarn org.objectweb.asm.**
-dontwarn org.osgi.**
-dontwarn org.apache.commons.compress.harmony.**

# viewModels() builds AppModel through its (Application) constructor by reflection.
-keepclassmembers class com.ehoeve.canlens.AppModel { <init>(android.app.Application); }

# Readable stack traces: line numbers stay, file names are shortened; mapping.txt turns names back.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
