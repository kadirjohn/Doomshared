package dev.kc4ca.doomshared.watcher;

import dev.kc4ca.doomshared.watcher.ILogLineCallback;

interface IPrivilegedShellService {
    void startEventsStream(ILogLineCallback callback) = 1;
    void stopEventsStream() = 2;
    String dumpActivityPermissions() = 3;
    boolean grantManageMedia(String packageName) = 4;
    int getUid() = 5;
    void startDaemonWatcher(String appPackage, String secretToken) = 6;
    void stopDaemonWatcher() = 7;
    boolean isDaemonRunning() = 8;
    // Official Shizuku UserService destroy transaction (FIRST_CALL_TRANSACTION + 16777114)
    void destroy() = 16777114;
}
