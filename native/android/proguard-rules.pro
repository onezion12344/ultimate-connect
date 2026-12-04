# LiteRT-LM: Kotlin API + JNI entry points + reflection used by gson/kotlin-reflect.
-keep class com.google.ai.edge.litertlm.** { *; }
-keepclasseswithmembernames class * { native <methods>; }
-keep class kotlin.Metadata { *; }
-keep class kotlin.reflect.** { *; }
-keepclassmembers class kotlin.Metadata { public <methods>; }
-dontwarn kotlin.**
-dontwarn org.jetbrains.annotations.**

# Shizuku loads the UserService class by name in a separate process.
-keep class ai.onezion.phoneclip.ExecService { *; }
-keep class ai.onezion.phoneclip.IExec { *; }
-keep class ai.onezion.phoneclip.IExec$Stub { *; }
