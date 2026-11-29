# The shrinker's rules for a release build (ADR-175).
# JNA finds its classes, Structure fields and Library methods by reflection,
# and its native dispatch calls back into Java by name.
-keep class com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.** { public *; }
-dontwarn java.awt.**
# The generated bindings: Structures, callback interfaces and the Library
# JNA proxies (uniffi/deptheos_ffi/deptheos_ffi.kt).
-keep class uniffi.deptheos_ffi.** { *; }
