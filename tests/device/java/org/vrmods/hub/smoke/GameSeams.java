package org.vrmods.hub.smoke;

import android.content.Context;
import android.content.Intent;
import org.json.JSONArray;
import org.json.JSONObject;
import org.vrmods.hub.build.PackagePort;
import org.vrmods.hub.build.ShellBackend;
import org.vrmods.hub.core.HubEngine;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Every assumption the device tests make about production code, in one place, so a change there
 * needs one file reconciled. Frozen in docs/GAME-BUILD-PACK.md: HubEngine.transport / Transport.open(URL),
 * HubEngine.userActionRequirement, PackagePort, ShellBackend, the journal layout (9.1, 9.2), package-op.json
 * and the GAME_JOB_RESUME intent (9.4). NOT frozen (looked up by shape; a missing seam fails the mode with a
 * "Seam missing" message): how instrumentation reaches HubEngine's PackagePort and how it hands the
 * InstrumentationShell to the job runner.
 */
final class GameSeams {
    private GameSeams() {}
    static final String HUB = "org.vrmods.hub";
    static final String RESUME_ACTION = "org.vrmods.hub.action.GAME_JOB_RESUME";
    static final String JOB_SERVICE = "org.vrmods.hub.game.GameJobService";
    /** Classes searched for a static, non-final ShellBackend field (test override of LocalAdbShell). */
    static final String[] SHELL_HOLDERS = {"org.vrmods.hub.game.GameJobService", "org.vrmods.hub.game.GameShell",
            "org.vrmods.hub.game.GameShells", "org.vrmods.hub.game.LocalAdbShell", "org.vrmods.hub.game.GameJobRunner",
            "org.vrmods.hub.game.GameFlows"};
    static final int USER_ACTION_UNSPECIFIED = 0, USER_ACTION_REQUIRED = 1;

    // ---- HubEngine.transport -------------------------------------------------------------------------------
    static Object installTransport(FakeGithubTransport handler) throws Exception {
        Field field = staticField(HubEngine.class, "transport");
        Class<?> type = field.getType();
        if (!type.isInterface()) throw new AssertionError("Seam mismatch: HubEngine.transport is not an interface type");
        Object proxy = Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, handler);
        Object previous = field.get(null);
        field.set(null, proxy);
        return previous;
    }
    static void restoreTransport(Object previous) {
        try { staticField(HubEngine.class, "transport").set(null, previous); } catch (Throwable ignored) { }
    }

    // ---- HubEngine.userActionRequirement ------------------------------------------------------------------
    static int setUserActionRequirement(int value) throws Exception {
        Field field = staticField(HubEngine.class, "userActionRequirement");
        int previous = field.getInt(null);
        field.setInt(null, value);
        return previous;
    }

    // ---- PackagePort --------------------------------------------------------------------------------------
    static PackagePort packagePort(HubEngine engine) throws Exception {
        Object self = engine; // HubEngine is final: compiles whether or not it implements PackagePort
        if (self instanceof PackagePort) return (PackagePort) self;
        for (Method method : HubEngine.class.getDeclaredMethods()) {
            if (method.getParameterTypes().length == 0 && PackagePort.class.isAssignableFrom(method.getReturnType())) {
                method.setAccessible(true);
                return (PackagePort) method.invoke(Modifier.isStatic(method.getModifiers()) ? null : engine);
            }
        }
        for (Field field : HubEngine.class.getDeclaredFields()) {
            if (PackagePort.class.isAssignableFrom(field.getType())) {
                field.setAccessible(true);
                Object value = field.get(Modifier.isStatic(field.getModifiers()) ? null : engine);
                if (value != null) return (PackagePort) value;
            }
        }
        throw new AssertionError("Seam missing: HubEngine implements no PackagePort and exposes no PackagePort accessor");
    }

    // ---- ShellBackend override ----------------------------------------------------------------------------
    /** Returns {field, previous} or null when no holder exists. */
    static Object[] installShell(ShellBackend shell) throws Exception {
        for (String name : SHELL_HOLDERS) {
            Class<?> holder;
            try { holder = Class.forName(name, true, HubEngine.class.getClassLoader()); }
            catch (ClassNotFoundException absent) { continue; }
            for (Field field : holder.getDeclaredFields()) {
                int modifiers = field.getModifiers();
                if (Modifier.isStatic(modifiers) && !Modifier.isFinal(modifiers) && field.getType() == ShellBackend.class) {
                    field.setAccessible(true);
                    Object previous = field.get(null);
                    field.set(null, shell);
                    return new Object[]{field, previous};
                }
            }
        }
        return null;
    }
    static void restoreShell(Object[] installed) {
        if (installed == null) return;
        try { ((Field) installed[0]).set(null, installed[1]); } catch (Throwable ignored) { }
    }

    // ---- Journal seeding (9.1 / 9.2) ----------------------------------------------------------------------
    static String newRunId() {
        SimpleDateFormat format = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        byte[] random = new byte[4];
        new SecureRandom().nextBytes(random);
        return format.format(new Date()) + "-" + SmokeSupport.hex(random);
    }
    static File jobsDir(Context hub) { return new File(hub.getFilesDir(), "rdr-jobs"); }
    static File activeFile(Context hub) { return new File(jobsDir(hub), "active"); }
    static File runDir(Context hub, String runId) { return new File(jobsDir(hub), runId); }
    static File journalFile(Context hub, String runId) { return new File(runDir(hub, runId), "journal.json"); }
    static File packageOpFile(Context hub, String runId) { return new File(runDir(hub, runId), "package-op.json"); }
    static File setDir(Context hub, String runId) { return new File(new File(hub.getExternalFilesDir(null), "rdr-set"), runId); }
    static File savesDir(Context hub, String runId) { return new File(new File(hub.getExternalFilesDir(null), "rdr-saves"), runId); }
    static File pendingSelfUpdate(Context hub) { return new File(hub.getFilesDir(), "self-update/pending.json"); }

    /**
     * A CREATED journal exactly as the UI would leave it after the typed confirmation, using only the
     * fields of section 9.2. Unknown-at-CREATED objects are empty, like "error". The job resolves the release,
     * key and set itself.
     */
    static JSONObject createdJournal(String runId, String flow, String packageName, String installedClass,
                                     String installedSigner, long exportAfter) throws Exception {
        long now = System.currentTimeMillis();
        return new JSONObject().put("formatVersion", 1).put("runId", runId).put("flow", flow).put("modId", "rdr1")
                .put("packageName", packageName).put("state", "CREATED").put("waiting", "")
                .put("createdAt", now).put("updatedAt", now).put("attempt", 0)
                .put("installedClass", installedClass).put("installedSignerSha256", installedSigner).put("keySha256", "")
                .put("payload", new JSONObject()).put("set", new JSONObject().put("apks", new JSONArray()))
                .put("saves", new JSONObject().put("waived", false).put("waiverTyped", "").put("exportAfter", exportAfter).put("files", new JSONArray()))
                .put("op", new JSONObject()).put("error", new JSONObject())
                // The typed confirmation (GameJob.CONFIRM_REINSTALL), checked at PREFLIGHT_OK for flows a and c1.
                .put("confirmTyped", "key-update".equals(flow) ? "" : "REINSTALL")
                .put("history", new JSONArray().put(new JSONObject().put("state", "CREATED").put("ts", now)));
    }
    static void seedJob(Context hub, JSONObject journal) throws Exception {
        String runId = journal.getString("runId");
        File active = activeFile(hub);
        if (active.exists()) throw new AssertionError("Another RDR job is active: " + SmokeSupport.readText(active, 256));
        File dir = runDir(hub, runId);
        if (!dir.mkdirs() && !dir.isDirectory()) throw new IOException("Cannot create " + dir);
        writeAtomic(journalFile(hub, runId), canonical(journal).getBytes(StandardCharsets.US_ASCII));
        writeAtomic(active, runId.getBytes(StandardCharsets.US_ASCII)); // the lock; written before the job starts
    }
    static void resume(Context hub, String runId) {
        Intent intent = new Intent(RESUME_ACTION).setClassName(HUB, JOB_SERVICE).putExtra("runId", runId);
        hub.startForegroundService(intent);
    }
    static JSONObject readJournal(Context hub, String runId) throws Exception {
        File file = journalFile(hub, runId);
        if (!file.isFile()) return null;
        return new JSONObject(SmokeSupport.readText(file, 1024 * 1024));
    }

    static void writeAtomic(File target, byte[] bytes) throws IOException {
        File tmp = new File(target.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) { out.write(bytes); out.getFD().sync(); }
        if (!tmp.renameTo(target)) throw new IOException("Cannot rename " + tmp);
    }

    // ---- Canonical JSON (2.1) -----------------------------------------------------------------------------
    static String canonical(Object value) {
        StringBuilder out = new StringBuilder();
        write(out, value);
        return out.append('\n').toString();
    }
    private static void write(StringBuilder out, Object value) {
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            List<String> keys = new ArrayList<>();
            for (Iterator<String> it = object.keys(); it.hasNext(); ) keys.add(it.next());
            Collections.sort(keys); // ASCII-only keys: String order == byte order
            out.append('{');
            for (int i = 0; i < keys.size(); i++) {
                if (i > 0) out.append(',');
                string(out, keys.get(i)); out.append(':'); write(out, object.opt(keys.get(i)));
            }
            out.append('}');
        } else if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value;
            out.append('[');
            for (int i = 0; i < array.length(); i++) { if (i > 0) out.append(','); write(out, array.opt(i)); }
            out.append(']');
        } else if (value instanceof String) string(out, (String) value);
        else if (value instanceof Boolean) out.append(value.toString());
        else if (value instanceof Integer || value instanceof Long) {
            long number = ((Number) value).longValue();
            if (number < 0 || number > 9007199254740991L) throw new IllegalArgumentException("Canonical integers are 0..2^53-1");
            out.append(number);
        } else throw new IllegalArgumentException("Not canonical JSON: " + value);
    }
    private static void string(StringBuilder out, String text) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 0x20 || c > 0x7e) throw new IllegalArgumentException("Canonical strings are printable ASCII");
            if (c == '"' || c == '\\') out.append('\\');
            out.append(c);
        }
        out.append('"');
    }

    private static Field staticField(Class<?> owner, String name) throws Exception {
        Field field;
        try { field = owner.getDeclaredField(name); }
        catch (NoSuchFieldException missing) { throw new AssertionError("Seam missing: " + owner.getSimpleName() + "." + name); }
        if (!Modifier.isStatic(field.getModifiers()) || Modifier.isFinal(field.getModifiers()))
            throw new AssertionError("Seam mismatch: " + owner.getSimpleName() + "." + name + " must be static and non-final");
        field.setAccessible(true);
        return field;
    }
}
