package org.vrmods.hub.core;

import java.net.URI;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Pure policy kept separate from Android for deterministic regression tests. */
public final class UpdatePolicy {
    private UpdatePolicy() {}
    private static final Pattern VERSION = Pattern.compile("^[vV]?(\\d+)\\.(\\d+)(?:\\.(\\d+))?(?:\\.(\\d+))?(?:[-+].*)?$");
    public static boolean validRepo(String value) {
        return value != null && value.matches("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+") && !value.contains("..");
    }
    public static boolean allowedUrl(String value) {
        try {
            URI uri = URI.create(value);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getUserInfo() != null || (uri.getPort() != -1 && uri.getPort() != 443)) return false;
            String host = uri.getHost();
            if (host == null) return false;
            host = host.toLowerCase(Locale.ROOT);
            return host.equals("api.github.com") || host.equals("github.com") || host.equals("objects.githubusercontent.com") || host.equals("release-assets.githubusercontent.com");
        } catch (RuntimeException e) { return false; }
    }
    public static boolean validDigest(String value) { return value != null && value.matches("(?i)[0-9a-f]{64}"); }
    public static boolean currentSession(int expected, int callback) { return expected >= 0 && expected == callback; }
    public static boolean resumeIdentity(String url, long size, String digest, String previousUrl, long previousSize, String previousDigest) {
        return allowedUrl(url) && size > 0 && size == previousSize && validDigest(digest)
                && url.equals(previousUrl) && digest.equalsIgnoreCase(previousDigest);
    }
    public static boolean validContentRange(String header, long offset, long expectedSize) {
        if (header == null || offset <= 0 || expectedSize <= offset) return false;
        Matcher range = Pattern.compile("bytes (\\d+)-(\\d+)/(\\d+)").matcher(header);
        if (!range.matches()) return false;
        try {
            return Long.parseLong(range.group(1)) == offset && Long.parseLong(range.group(2)) == expectedSize - 1
                    && Long.parseLong(range.group(3)) == expectedSize;
        } catch (NumberFormatException invalid) { return false; }
    }
    public static boolean verifiedReleaseMatches(String liveTag, String liveDigest, String verifiedTag, String verifiedDigest) {
        return liveTag != null && liveTag.equals(verifiedTag) && validDigest(verifiedDigest)
                && liveDigest != null && verifiedDigest.equalsIgnoreCase(liveDigest);
    }
    /** null means not comparable; prerelease/build labels are intentionally not ordered. */
    public static Integer compareVersions(String candidate, String installed) {
        if (candidate == null || installed == null) return null;
        if (candidate.equals(installed)) return 0;
        Matcher a = VERSION.matcher(candidate.trim()), b = VERSION.matcher(installed.trim());
        if (!a.matches() || !b.matches() || candidate.contains("-") || installed.contains("-") || candidate.contains("+") || installed.contains("+")) return null;
        try {
            for (int i = 1; i <= 4; i++) {
                long av = a.group(i) == null ? 0 : Long.parseLong(a.group(i));
                long bv = b.group(i) == null ? 0 : Long.parseLong(b.group(i));
                if (av != bv) return Long.compare(av, bv);
            }
            return 0;
        } catch (NumberFormatException e) { return null; }
    }
    public static boolean acceptableVersion(long installedCode, long candidateCode, boolean installed) {
        return candidateCode >= 0 && (!installed || candidateCode >= installedCode);
    }
    /** A verified APK saved for later stays offered only while the installed package could still accept it
     *  (a newer or differently signed build installed meanwhile, e.g. a local build, makes it stale). */
    public static boolean readyInstallable(long installedCode, long candidateCode, boolean installedSignerMismatch) {
        return !installedSignerMismatch && acceptableVersion(installedCode, candidateCode, true);
    }
    private static final Pattern SELF_VERSION = Pattern.compile("^(0|[1-9][0-9]{0,3})\\.(0|[1-9][0-9]?)\\.(0|[1-9][0-9]?)$");
    private static final Pattern SELF_ASSET = Pattern.compile("^VR-Mods-Hub-([0-9.]{5,12})\\.apk$");
    /** Hub self-update versionCode = X*10000 + Y*100 + Z for a stable "X.Y.Z"; -1 when invalid or zero. */
    public static long selfVersionCode(String version) {
        if (version == null) return -1;
        Matcher m = SELF_VERSION.matcher(version);
        if (!m.matches()) return -1;
        long code = Long.parseLong(m.group(1)) * 10000 + Long.parseLong(m.group(2)) * 100 + Long.parseLong(m.group(3));
        return code > 0 ? code : -1;
    }
    /** "X.Y.Z" from "VR-Mods-Hub-X.Y.Z.apk", or null. */
    public static String selfAssetVersion(String assetName) {
        if (assetName == null) return null;
        Matcher m = SELF_ASSET.matcher(assetName);
        return m.matches() && selfVersionCode(m.group(1)) > 0 ? m.group(1) : null;
    }
    /** The release is usable only when the tag is exactly "v" + the asset version. */
    public static String selfReleaseVersion(String tag, String assetName) {
        String version = selfAssetVersion(assetName);
        return version != null && ("v" + version).equals(tag) ? version : null;
    }
    /** runId = yyyyMMdd-HHmmss-<8 hex> (docs/GAME-BUILD-PACK.md 9.1). */
    public static boolean validRunId(String value) { return value != null && value.matches("[0-9]{8}-[0-9]{6}-[0-9a-f]{8}"); }
    public static boolean validSplitName(String value) { return value != null && value.matches("[A-Za-z0-9_]{1,32}"); }
    /** package-op.json bytes: sorted keys, no whitespace, one trailing newline. The message is reduced to printable ASCII. */
    public static String packageOpJson(String kind, String message, int sessionId, int status, long ts) {
        return "{\"kind\":" + jsonString(kind) + ",\"message\":" + jsonString(message) + ",\"sessionId\":" + sessionId
                + ",\"status\":" + status + ",\"ts\":" + ts + "}\n";
    }
    /** self-update/pending.json bytes (canonical JSON). */
    public static String selfPendingJson(long ts, long versionCode) {
        return "{\"ts\":" + Math.max(0, ts) + ",\"versionCode\":" + Math.max(0, versionCode) + "}\n";
    }
    static String jsonString(String value) {
        String text = value == null ? "" : value;
        StringBuilder out = new StringBuilder(Math.min(text.length(), 512) + 2).append('"');
        for (int i = 0; i < text.length() && i < 512; i++) {
            char c = text.charAt(i);
            if (c == '"' || c == '\\') out.append('\\').append(c);
            else out.append(c >= 0x20 && c <= 0x7e ? c : '?');
        }
        return out.append('"').toString();
    }
    /** A release file that carries the APK inside: a ZIP, or a mod file ({@code .vrmod}) of a game the Hub installs itself. */
    public static boolean archiveAsset(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".zip") || lower.endsWith(".vrmod");
    }
    public static boolean matchesAsset(String name, String glob) {
        if (name == null || glob == null || glob.length() > 160) return false;
        StringBuilder regex = new StringBuilder("^");
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            if (c == '*') regex.append(".*");
            else if (c == '?') regex.append('.');
            else regex.append(Pattern.quote(String.valueOf(c)));
        }
        return name.matches(regex.append('$').toString());
    }

    /**
     * The tag named by the Location of {@code https://github.com/<repo>/releases/latest} (a web redirect that GitHub's
     * 60-requests-per-hour API limit does not count). Returns the tag, "" when the repo has no stable release (the
     * redirect goes to the release list), or null when the answer is not recognised (renamed repo, other page).
     */
    public static String latestTagFromLocation(String repo, String location) {
        if (!validRepo(repo) || location == null) return null;
        String prefix = "https://github.com/" + repo.toLowerCase(Locale.ROOT) + "/releases";
        String value = location.trim();
        if (value.startsWith("/")) value = "https://github.com" + value;
        int query = value.indexOf('?'); if (query >= 0) value = value.substring(0, query);
        int fragment = value.indexOf('#'); if (fragment >= 0) value = value.substring(0, fragment);
        if (!value.toLowerCase(Locale.ROOT).startsWith(prefix)) return null;
        String rest = value.substring(prefix.length());
        if (rest.isEmpty() || rest.equals("/")) return "";
        if (!rest.startsWith("/tag/")) return null;
        String encoded = rest.substring(5);
        if (encoded.isEmpty() || encoded.contains("/")) return null;
        try {
            String tag = java.net.URLDecoder.decode(encoded.replace("+", "%2B"), "UTF-8");
            return tag.isEmpty() || tag.length() > 200 || tag.contains("/") ? null : tag;
        } catch (Exception e) { return null; }
    }
    /**
     * When the GitHub API may be asked again after a 403/429: {@code retry-after} seconds, else
     * {@code x-ratelimit-reset} (UTC epoch seconds) when {@code x-ratelimit-remaining} is 0, else one minute.
     * Clamped to between one minute and 65 minutes from now (the limit window is one hour).
     */
    public static long rateLimitRetryAt(String remaining, String reset, String retryAfter, long nowMs) {
        long at = nowMs + 60_000L;
        try { if (retryAfter != null && !retryAfter.trim().isEmpty()) at = nowMs + Long.parseLong(retryAfter.trim()) * 1000L; }
        catch (NumberFormatException ignored) { }
        if (retryAfter == null || retryAfter.trim().isEmpty()) {
            try { if ("0".equals(remaining == null ? null : remaining.trim()) && reset != null) at = Long.parseLong(reset.trim()) * 1000L; }
            catch (NumberFormatException ignored) { }
        }
        return Math.max(nowMs + 60_000L, Math.min(at, nowMs + 65L * 60_000L));
    }
}
