package org.wip.complete;

/**
 * Minimal pure-JDK subprocess helper used by CompleteExamplePlugin.capabilityWithProcessWatcher()
 * to demonstrate process monitoring without invoking an OS shell interpreter (e.g. cmd.exe /c).
 *
 * Implemented in pure Java with no Kotlin stdlib dependency so it runs reliably from the plugin
 * JAR alone regardless of the host application's classpath layout.
 */
public final class SafeEchoHelper {
    private SafeEchoHelper() {
    }

    public static void main(String[] args) {
        System.out.println(String.join(" ", args));
    }
}
