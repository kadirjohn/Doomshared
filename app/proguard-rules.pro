# Doomshared proguard rules

# libxposed entry points loaded reflectively
-keep class dev.kc4ca.doomshared.xposed.** { *; }

# Xposed module entry point
-keep class dev.kc4ca.doomshared.DoomsharedModule { *; }
