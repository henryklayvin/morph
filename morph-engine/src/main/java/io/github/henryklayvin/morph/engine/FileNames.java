package io.github.henryklayvin.morph.engine;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Safe handling of file names that come from users or from the browser. */
public final class FileNames {

    private static final int MAX_BASE_LENGTH = 120;
    /** Device names: Windows opens the device instead of a file, whatever the extension. */
    private static final Set<String> WINDOWS_RESERVED = Set.of("con", "prn", "aux", "nul", "conin$", "conout$");
    /** COM and LPT followed by a digit, superscripts included (COM¹ is a device too). */
    private static final Pattern WINDOWS_PORT = Pattern.compile("(com|lpt)[0-9¹²³]");

    private FileNames() {
    }

    /** Lower-case extension without the dot, or an empty string. */
    public static String extension(String fileName) {
        String name = lastSegment(fileName);
        int dot = name.lastIndexOf('.');
        return dot <= 0 || dot == name.length() - 1 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /** Name without directories and without the last extension. Not necessarily safe; see {@link #sanitize}. */
    public static String base(String fileName) {
        String name = lastSegment(fileName);
        int dot = name.lastIndexOf('.');
        return dot <= 0 ? name : name.substring(0, dot);
    }

    /** Whether the text can be used as a file name component on every supported platform. */
    public static boolean isSafe(String name) {
        return !name.isEmpty() && name.length() <= MAX_BASE_LENGTH && name.equals(sanitize(name));
    }

    /**
     * Turns any text into a plain, portable name: no separators, no control characters, no NTFS stream marker
     * ({@code :}), no reserved device names, no leading or trailing dots and spaces.
     */
    public static String sanitize(String raw) {
        StringBuilder out = new StringBuilder(Math.min(raw.length(), MAX_BASE_LENGTH));
        raw.codePoints().forEach(cp -> {
            boolean forbidden = cp < 0x20 || (cp >= 0x7f && cp <= 0x9f) || "<>:\"/\\|?*".indexOf(cp) >= 0
                    || Character.getType(cp) == Character.FORMAT
                    || Character.getType(cp) == Character.SURROGATE;
            out.appendCodePoint(forbidden ? '_' : cp);
        });
        String name = out.toString();
        if (name.length() > MAX_BASE_LENGTH) {
            int end = Character.isHighSurrogate(name.charAt(MAX_BASE_LENGTH - 1))
                    ? MAX_BASE_LENGTH - 1 : MAX_BASE_LENGTH;
            name = name.substring(0, end);
        }
        name = name.replaceAll("^[. ]+|[. ]+$", "");
        // Windows ignores spaces before the extension, so "con .png" is the console as well.
        String stem = (name.contains(".") ? name.substring(0, name.indexOf('.')) : name).stripTrailing()
                .toLowerCase(Locale.ROOT);
        if (WINDOWS_RESERVED.contains(stem) || WINDOWS_PORT.matcher(stem).matches()) {
            name = "_" + name;
        }
        return name.isEmpty() ? "arquivo" : name;
    }

    private static String lastSegment(String fileName) {
        int slash = Math.max(fileName.lastIndexOf('/'), fileName.lastIndexOf('\\'));
        return fileName.substring(slash + 1);
    }
}
