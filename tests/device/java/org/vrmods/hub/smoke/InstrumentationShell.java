package org.vrmods.hub.smoke;

import android.app.UiAutomation;
import android.os.ParcelFileDescriptor;
import org.vrmods.hub.build.ShellBackend;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Test ShellBackend (docs/GAME-BUILD-PACK.md section 10): runs commands as uid 2000 through
 * UiAutomation.executeShellCommandRw("sh"), so the command text is interpreted by a real shell
 * (executeShellCommand alone splits on spaces and runs no shell). Same wrapping and limits as the
 * production LocalAdbShell: "(cmd) 2>&1; echo __VRMODS_RC=$?", at most 10 s and 64 KiB of output.
 * Verification code in the smoke tests may use {@link #runUnbounded} for long reads (hashing large APKs);
 * the Hub under test only ever receives this object through the ShellBackend interface.
 */
public final class InstrumentationShell implements ShellBackend {
    public static final long TIMEOUT_MS = 10_000;
    public static final int MAX_OUTPUT = 64 * 1024;
    static final String RC_MARKER = "__VRMODS_RC=";
    private final UiAutomation automation;
    private final ExecutorService reader = Executors.newCachedThreadPool(runnable -> {
        Thread thread = new Thread(runnable, "instrumentation-shell"); thread.setDaemon(true); return thread;
    });
    private volatile Boolean available;
    private volatile int commands;

    public InstrumentationShell(UiAutomation automation) { this.automation = automation; }

    @Override public String name() { return "instrumentation"; }

    @Override public boolean available() {
        Boolean known = available;
        if (known != null) return known;
        boolean result;
        try { Result probe = run("id -u"); result = probe.exitCode == 0 && "2000".equals(probe.output.trim()); }
        catch (Exception unavailable) { result = false; }
        available = result;
        return result;
    }

    @Override public Result run(String command) throws IOException { return execute(command, TIMEOUT_MS, MAX_OUTPUT); }

    /** Test-side verification only (large hashes, dumpsys); never handed to the Hub. */
    public Result runUnbounded(String command, long timeoutMs) throws IOException { return execute(command, timeoutMs, 8 * 1024 * 1024); }

    public int commandCount() { return commands; }

    @Override public void close() { reader.shutdownNow(); }

    private Result execute(String command, long timeoutMs, int maxOutput) throws IOException {
        if (command == null || command.indexOf('\n') >= 0 || command.indexOf('\r') >= 0 || command.indexOf('\0') >= 0)
            throw new IOException("Shell command must be a single line");
        commands++;
        ParcelFileDescriptor[] pipes = automation.executeShellCommandRw("sh");
        ParcelFileDescriptor output = pipes[0], input = pipes[1];
        Future<byte[]> pending = reader.submit(() -> {
            try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(output)) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int count;
                // Allow the marker line beyond the payload cap; anything larger is an error, not a truncation.
                while ((count = in.read(buffer)) != -1) {
                    bytes.write(buffer, 0, count);
                    if (bytes.size() > maxOutput + 64) throw new IOException("Shell output exceeds " + maxOutput + " bytes");
                }
                return bytes.toByteArray();
            }
        });
        try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(input)) {
            out.write(("(" + command + ") 2>&1; echo " + RC_MARKER + "$?\nexit\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        }
        byte[] raw;
        try { raw = pending.get(timeoutMs, TimeUnit.MILLISECONDS); }
        catch (TimeoutException timeout) {
            pending.cancel(true);
            try { output.close(); } catch (IOException ignored) { }
            throw new IOException("Shell command timed out after " + timeoutMs + " ms");
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof IOException) throw (IOException) cause;
            throw new IOException(cause);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt(); throw new IOException("Interrupted");
        }
        return parse(new String(raw, StandardCharsets.UTF_8), maxOutput);
    }

    /** Splits the wrapped output into the command output and the exit code from the last marker line. */
    static Result parse(String text, int maxOutput) throws IOException {
        int end = text.length();
        if (end > 0 && text.charAt(end - 1) == '\n') end--;
        int lineStart = text.lastIndexOf('\n', end - 1) + 1;
        String last = text.substring(lineStart, end);
        if (!last.startsWith(RC_MARKER)) throw new IOException("Shell exit status missing");
        int code;
        try { code = Integer.parseInt(last.substring(RC_MARKER.length()).trim()); }
        catch (NumberFormatException invalid) { throw new IOException("Shell exit status unreadable"); }
        String body = text.substring(0, lineStart);
        if (body.getBytes(StandardCharsets.UTF_8).length > maxOutput) throw new IOException("Shell output exceeds " + maxOutput + " bytes");
        return new Result(code, body);
    }
}
