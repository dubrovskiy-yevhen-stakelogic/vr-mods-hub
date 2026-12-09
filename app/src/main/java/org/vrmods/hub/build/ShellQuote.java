package org.vrmods.hub.build;

import java.util.regex.Pattern;

/**
 * Builds the only paths {@link SaveBridge} may pass to the shell (docs/GAME-BUILD-PACK.md section 10): one of three fixed
 * roots plus path parts of {@code [A-Za-z0-9._-]}, never "." or "..", single-quoted. Because a part can never contain a
 * quote, a space or a shell metacharacter, no text from a user, a file listing or a pack can change a command.
 * The game's {@code files} folder ({@link #GAME_FILES}) is not a root: it may be named only by the read-only owner check
 * ({@link #quoteOwnerCheck}), never by a command that writes.
 */
public final class ShellQuote {
    /** The modded game's rdrvr folder (save-export, save-import, configs, save-transfer.log). */
    public static final String RDR_DATA = "/sdcard/Android/data/com.rockstargames.rdr/files/rdrvr";
    /**
     * The game's {@code files} folder (parent of {@link #RDR_DATA}). Only the owner check may name it: the game must
     * create it and {@code rdrvr} itself (a shell-made folder stays owned by uid 2000 and the game gets EACCES).
     */
    public static final String GAME_FILES = "/sdcard/Android/data/com.rockstargames.rdr/files";
    /** The Hub's own save backups (getExternalFilesDir()/rdr-saves). */
    public static final String HUB_SAVES = "/sdcard/Android/data/org.vrmods.hub/files/rdr-saves";
    /** The second save copy that survives a Hub uninstall. */
    public static final String DOCS_SAVES = "/sdcard/Documents/VRModsHub/rdr1-saves";
    private static final String[] ROOTS = {RDR_DATA, HUB_SAVES, DOCS_SAVES};
    private static final Pattern PART = Pattern.compile("[A-Za-z0-9._-]{1,128}");

    private ShellQuote() { }

    /** True for one safe path part (a file or folder name). */
    public static boolean safeName(String name) {
        return name != null && PART.matcher(name).matches() && !".".equals(name) && !"..".equals(name);
    }

    /** {@code base/part/part…} after checking every part; {@code base} is a root or an allowed path below one. */
    public static String join(String root, String... parts) {
        checkRoot(root);
        StringBuilder out = new StringBuilder(root);
        for (String part : parts) {
            for (String piece : part.split("/", -1)) {
                if (!safeName(piece)) throw new IllegalArgumentException("unsafe path part");
                out.append('/').append(piece);
            }
        }
        return out.toString();
    }

    /** The single-quoted form of an allowed path (a root or a path built by {@link #join}). */
    public static String quote(String path) {
        if (!allowed(path)) throw new IllegalArgumentException("path outside the allowed roots");
        return "'" + path + "'";
    }

    /**
     * The single-quoted form of one of exactly two paths, {@link #GAME_FILES} or {@link #RDR_DATA}, for the read-only
     * {@code stat -c '%n|%u'} owner check. Anything else (also a path below them) is refused.
     */
    public static String quoteOwnerCheck(String path) {
        if (!GAME_FILES.equals(path) && !RDR_DATA.equals(path)) throw new IllegalArgumentException("owner check outside the game folders");
        return "'" + path + "'";
    }

    /** A path is allowed when it is a root, or a root followed by safe parts. */
    public static boolean allowed(String path) {
        if (path == null) return false;
        for (String root : ROOTS) {
            if (path.equals(root)) return true;
            if (!path.startsWith(root + "/")) continue;
            for (String piece : path.substring(root.length() + 1).split("/", -1)) if (!safeName(piece)) return false;
            return true;
        }
        return false;
    }

    private static void checkRoot(String base) {
        if (!allowed(base)) throw new IllegalArgumentException("unknown root");
    }
}
