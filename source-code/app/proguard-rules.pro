# OkHttp looks for these optional TLS providers; they are not on Android, so ignore them.
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# Keep crash reports readable.
-dontobfuscate
-keepattributes SourceFile,LineNumberTable
