package org.vrmods.hub.core;

import org.json.JSONArray;
import org.json.JSONObject;
import org.vrmods.hub.build.RecipePack;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Release discovery only. A GitHub checksum is not an author-signature or compatibility verdict.
 * For {@code updatePolicy: "game-build"} (docs/GAME-BUILD-PACK.md section 6) only the asset named
 * {@code VRMods-<id>-<version>-<installed package>-<installed variant>.vrmod} is a candidate; more than one is invalid.
 */
public final class PersonalFeed {
    public static final long MAX_PACK_BYTES = 256L * 1024 * 1024;
    public static final String GAME_BUILD = "game-build";
    private PersonalFeed() { }
    public static void apply(JSONObject mod, JSONObject release) throws Exception {
        String id = mod.getString("id"), repo = mod.getString("repo");
        if (!id.matches("[a-z0-9_-]{1,50}") || !UpdatePolicy.validRepo(repo)) throw new HubException("core.error.catalog");
        boolean gameBuild = GAME_BUILD.equals(mod.optString("updatePolicy"));
        String[] target = gameBuild ? gameTarget(mod) : null;
        List<JSONObject> accepted = new ArrayList<>();
        JSONArray assets = release.optJSONArray("assets");
        if (assets != null && (!gameBuild || target[2].isEmpty())) for (int i = 0; i < assets.length(); i++) {
            JSONObject asset = assets.getJSONObject(i);
            String name = asset.optString("name");
            if (!UpdatePolicy.matchesAsset(name, "VRMods-" + id + "-*.vrmod")) continue;
            String version = gameBuild ? RecipePack.assetVersion(name, target[0], target[1]) : null;
            if (gameBuild && version == null) continue;
            String url = asset.optString("browser_download_url"), digest = asset.optString("digest");
            long size = asset.optLong("size", -1);
            if (!url.startsWith("https://github.com/" + repo + "/releases/download/") || !UpdatePolicy.allowedUrl(url)) throw new HubException("core.error.unofficialAsset");
            if (!digest.startsWith("sha256:") || !UpdatePolicy.validDigest(digest.substring(7))) throw new HubException("core.error.invalidDigest");
            if (size <= 0 || size > MAX_PACK_BYTES) throw new HubException("core.error.invalidSize");
            if (accepted.size() >= 32) throw new HubException("core.error.ambiguousAsset");
            JSONObject candidate = new JSONObject().put("name", name).put("url", url).put("size", size).put("sha256", digest.substring(7).toLowerCase(Locale.ROOT));
            if (gameBuild) candidate.put("schemaVersion", 2).put("version", version).put("packageName", target[0]).put("engineVariant", target[1]);
            accepted.add(candidate);
        }
        if (gameBuild && accepted.size() > 1) throw new HubException(gameKey("game.invalidPack", "core.error.ambiguousAsset"));
        accepted.sort(Comparator.comparing(item -> item.optString("name")));
        JSONArray candidates = new JSONArray(); StringBuilder identity = new StringBuilder(id).append('\n').append(release.optString("tag_name"));
        for (JSONObject candidate : accepted) { candidates.put(candidate); identity.append('\n').append(candidate.getString("name")).append('\n').append(candidate.getString("sha256")); }
        mod.put("personalCandidates", candidates).put("personalAvailable", !accepted.isEmpty())
                .put("personalFeedStatus", gameBuild && !target[2].isEmpty() ? target[2] : accepted.isEmpty() ? "not_published" : "available")
                .put("personalReleaseVersion", gameBuild && accepted.size() == 1 ? accepted.get(0).getString("version") : release.optString("tag_name"))
                .put("personalReleaseToken", accepted.isEmpty() ? "" : digest(identity.toString()))
                .put("personalCheckedAt", System.currentTimeMillis());
        compare(mod);
    }
    /**
     * The (package, engine variant) a game-build mod selects assets for: the installed package (else the catalog
     * {@code packageName}) and {@code installedEngineVariant} when an installed-set probe recorded it, else the only
     * catalog {@code gameBuild.targets} variant for that package. Returns {package, variant, status} where status is
     * "" (selectable), "refused" (catalog {@code gameBuild.refused}, e.g. Netflix) or "unsupported" (no unique target).
     * Also records {@code gameBuildPackage}, {@code gameBuildVariant} and {@code gameBuildStatus} on the mod.
     */
    public static String[] gameTarget(JSONObject mod) {
        String installed = mod.optString("installedPackageName");
        String pkg = installed.isEmpty() ? mod.optString("packageName") : installed;
        JSONObject spec = mod.optJSONObject("gameBuild");
        String variant = "", status = "unsupported";
        JSONArray refused = spec == null ? null : spec.optJSONArray("refused");
        boolean isRefused = false;
        if (refused != null) for (int i = 0; i < refused.length(); i++) { JSONObject row = refused.optJSONObject(i); if (row != null && pkg.equals(row.optString("packageName"))) isRefused = true; }
        JSONArray targets = spec == null ? null : spec.optJSONArray("targets");
        if (isRefused) status = "refused";
        else if (targets != null) {
            String probed = mod.optString("installedEngineVariant");
            List<String> variants = new ArrayList<>();
            for (int i = 0; i < targets.length(); i++) {
                JSONObject row = targets.optJSONObject(i);
                if (row == null || !pkg.equals(row.optString("packageName"))) continue;
                String v = row.optString("engineVariant");
                if (RecipePack.VARIANT.matcher(v).matches() && !variants.contains(v)) variants.add(v);
            }
            if (!installed.isEmpty() && variants.contains(probed)) variant = probed;
            else if (variants.size() == 1) variant = variants.get(0);
            if (!variant.isEmpty()) status = "";
        }
        if (!status.isEmpty()) variant = "";
        try { mod.put("gameBuildPackage", pkg).put("gameBuildVariant", variant).put("gameBuildStatus", status.isEmpty() ? "ok" : status); } catch (Exception ignored) { }
        return new String[] { pkg, variant, status };
    }
    /** Uses the frozen game.* key once CoreMessages knows it, otherwise an existing equivalent key. */
    private static String gameKey(String key, String fallback) {
        return CoreMessages.english().containsKey(key) ? key : fallback;
    }
    public static void notPublished(JSONObject mod) {
        try {
            mod.put("personalCandidates", new JSONArray()).put("personalAvailable", false).put("personalFeedStatus", "not_published")
                    .put("personalReleaseVersion", "").put("personalReleaseToken", "").put("personalComparison", "unknown").put("personalCheckedAt", System.currentTimeMillis());
        } catch (Exception ignored) { }
    }
    public static void compare(JSONObject mod) {
        try {
            Integer order = mod.optBoolean("modVersionKnown") ? UpdatePolicy.compareVersions(mod.optString("personalReleaseVersion"), mod.optString("installedVersion")) : null;
            mod.put("personalComparison", order == null ? "unknown" : order > 0 ? "newer" : order < 0 ? "older" : "same");
            mod.put("personalComparisonBasis", "release-tag-only");
        } catch (Exception ignored) { }
    }
    public static boolean isNotifiable(JSONObject mod) {
        String comparison = mod.optString("personalComparison", "unknown");
        boolean gameBuild = GAME_BUILD.equals(mod.optString("updatePolicy"));
        // A game-build release notifies only an installed VR build that is older; a stock game is not nagged.
        return mod.optBoolean("installed") && mod.optBoolean("personalAvailable") && !mod.optBoolean("releaseCached", true)
                && ("source-only".equals(mod.optString("updatePolicy")) || gameBuild) && !"development".equals(mod.optString("channel"))
                && ("newer".equals(comparison) || (!gameBuild && "unknown".equals(comparison))) && !mod.optString("personalReleaseToken").isEmpty();
    }
    private static String digest(String value) throws Exception {
        byte[] bytes = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder(); for (byte b : bytes) hex.append(String.format(Locale.ROOT, "%02x", b & 255)); return hex.toString();
    }
}
