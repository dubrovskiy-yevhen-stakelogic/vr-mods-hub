package org.vrmods.hub.background;

/** Pure notification policy checks: no Android services, networking, or device writes. */
public final class BackgroundPolicyTest {
    private static int checks;
    public static void main(String[] args) {
        check(BackgroundChecks.isActionable(true, true, "update", "apk", "stable", false), "fresh installed update");
        check(!BackgroundChecks.isActionable(false, true, "update", "apk", "stable", false), "do not notify uninstalled games");
        check(!BackgroundChecks.isActionable(true, false, "update", "apk", "stable", false), "do not notify unavailable downloads");
        check(!BackgroundChecks.isActionable(true, true, "update", "apk", "development", false), "do not notify development channels");
        check(!BackgroundChecks.isActionable(true, true, "update", "source-only", "stable", false), "do not notify source-only mods");
        check(!BackgroundChecks.isActionable(true, true, "update", "apk", "stable", true), "do not notify stale cached releases");
        for (String status : new String[]{"error", "current", "ahead", "unknown", "signature_mismatch", "installing"}) {
            check(!BackgroundChecks.isActionable(true, true, status, "apk", "stable", false), "quiet state " + status);
        }
        String first = BackgroundChecks.releaseToken("gt2", "v1", "abc", "https://example.com/a.apk");
        check(first.equals(BackgroundChecks.releaseToken("gt2", "v1", "abc", "https://example.com/moved.apk")), "same digest/version does not renotify for moved URL");
        check(!first.equals(BackgroundChecks.releaseToken("gt2", "v2", "abc", "https://example.com/a.apk")), "new version has new token");
        check(!first.equals(BackgroundChecks.releaseToken("gt2", "v1", "changed", "https://example.com/a.apk")), "replacement digest has new token");
        check(!first.equals(BackgroundChecks.releaseToken("hp", "v1", "abc", "https://example.com/a.apk")), "different mod has different token");
        check(!BackgroundChecks.releaseToken("gt2", "v1", "", "https://example.com/a.apk")
            .equals(BackgroundChecks.releaseToken("gt2", "v1", "", "https://example.com/b.apk")), "URL fallback differentiates assets");
        check(BackgroundChecks.releaseToken("gt2", "", "abc", "https://example.com/a.apk") == null, "missing version is not actionable");
        check(BackgroundChecks.releaseToken("gt2", "v1", "abc", "") == null, "missing URL is not actionable");
        System.out.println("PASS: " + checks + " background notification policy checks; no Android operations.");
    }
    private static void check(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
        checks++;
    }
}
