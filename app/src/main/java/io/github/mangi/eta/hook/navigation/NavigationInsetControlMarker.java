package io.github.mangi.eta.hook.navigation;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Identifies a control by its accessibility structure when no resource ID is exposed. */
final class NavigationInsetControlMarker {
    private final MessageDigest digest = sha256();

    static String path(String parent, int childIndex, CharSequence kind) {
        if (kind == null || kind.length() == 0 || kind.length() > 200) return null;
        return parent == null ? kind.toString() : parent + "/" + childIndex + ":" + kind;
    }

    String marker(String path, int role) {
        return "layout:" + HexFormat.of().formatHex(
                digest.digest((path + "|" + role).getBytes(StandardCharsets.UTF_8)), 0, 16);
    }

    static String classLabel(CharSequence className) {
        if (className == null) return "控件";
        String name = className.toString();
        return name.substring(name.lastIndexOf('.') + 1);
    }

    private static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException unavailable) { throw new AssertionError(unavailable); }
    }
}
