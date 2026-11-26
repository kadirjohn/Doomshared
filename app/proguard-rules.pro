# Doomshared proguard rules

# libxposed entry points loaded reflectively
-keep class dev.kc4ca.doomshared.xposed.** { *; }

# Xposed module entry point
-keep class dev.kc4ca.doomshared.DoomsharedModule { *; }

# Shizuku UserService (loaded reflectively in privileged process) and AIDL IPC
-keep class dev.kc4ca.doomshared.watcher.ShizukuShellUserService { *; }
-keep class dev.kc4ca.doomshared.watcher.IPrivilegedShellService** { *; }
-keep class dev.kc4ca.doomshared.watcher.ILogLineCallback** { *; }
-keep class rikka.shizuku.** { *; }
