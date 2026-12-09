package org.vrmods.hub.build;

/**
 * A uid-2000 shell used only by {@link SaveBridge} (docs/GAME-BUILD-PACK.md section 10).
 * Production: {@code game/LocalAdbShell} (LocalAdbClient). Device tests: {@code InstrumentationShell}.
 * Implementations send {@code (<command>) 2>&1; echo __VRMODS_RC=$?} and parse the last line into {@link Result#exitCode}.
 */
public interface ShellBackend extends java.io.Closeable {
    final class Result { public final int exitCode; public final String output;
        public Result(int exitCode, String output) { this.exitCode = exitCode; this.output = output; } }
    String name();                 // "local-adb" | "instrumentation"
    boolean available();           // a cheap probe; never shows a prompt
    /** Runs one command as uid 2000 (shell). The command must take ≤ 10 s and produce ≤ 64 KiB of output; otherwise IOException. */
    Result run(String command) throws java.io.IOException;

    /** Wraps a command for a backend without an exit status (adb {@code shell:}): {@code (<command>) 2>&1; echo __VRMODS_RC=$?}. */
    static String wrap(String command) { return "(" + command + ") 2>&1; echo __VRMODS_RC=$?"; }

    /** Splits raw wrapped output into a Result; a missing marker is an IOException (the command did not finish). */
    static Result parse(String raw) throws java.io.IOException {
        String text = raw == null ? "" : raw.replace("\r", "");
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == '\n') end--;
        int lineStart = text.lastIndexOf('\n', end - 1) + 1;
        String last = text.substring(lineStart, end);
        if (!last.matches("__VRMODS_RC=[0-9]{1,3}")) throw new java.io.IOException("shell output has no exit marker");
        return new Result(Integer.parseInt(last.substring(12)), text.substring(0, lineStart));
    }
}
