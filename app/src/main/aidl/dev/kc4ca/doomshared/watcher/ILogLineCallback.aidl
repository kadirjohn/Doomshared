package dev.kc4ca.doomshared.watcher;

interface ILogLineCallback {
    oneway void onLogLine(String line);
    oneway void onStreamClosed(String reason);
}
