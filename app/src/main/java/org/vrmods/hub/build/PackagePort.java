package org.vrmods.hub.build;

/**
 * Package operations used by the game-build job (docs/GAME-BUILD-PACK.md section 9.4).
 * Implemented on Android by {@code HubEngine.packagePort()}; tests use a fake.
 * Install and uninstall results arrive asynchronously in
 * {@code <files>/rdr-jobs/<runId>/package-op.json}:
 * {"kind","message","sessionId","status","ts"}; status -1 = PENDING_USER_ACTION.
 * An uninstall result carries sessionId 0.
 */
public interface PackagePort {
    final class Apk { public final String split; public final java.io.File file;   // split "base" or "data0"…
        public Apk(String split, java.io.File file) { this.split = split; this.file = file; } }
    /** One session: MODE_FULL_INSTALL, or MODE_INHERIT_EXISTING when inherit; setSize(sum); writes "base.apk" / "split_<name>.apk"; commits. Returns the session id. */
    int install(String runId, String packageName, java.util.List<Apk> apks, boolean inherit) throws Exception;
    /** PackageInstaller.uninstall with an IntentSender (REQUEST_DELETE_PACKAGES). */
    void uninstall(String runId, String packageName) throws Exception;
    /** Abandons this run's uncommitted Hub sessions. */
    void abandon(String runId);
    /**
     * Abandons this run's sessions including a committed one that waits for a confirmation the Hub lost (process restart):
     * that session can never finish, and a new request replaces it.
     */
    default void abandonCommitted(String runId) { abandon(runId); }
    /** Resumable download through HubEngine.transport; verifies size and sha256. */
    java.io.File download(String url, long size, String sha256, java.io.File dest, java.util.function.LongConsumer progress) throws Exception;
    /** Raw JSON text of GET /repos/{repo}/releases/latest through HubEngine.transport (read-only). */
    String latestReleaseJson(String repo) throws Exception;
}
