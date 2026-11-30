package org.example;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.regex.Pattern;

enum DesktopPlatform {
    WINDOWS, LINUX, MAC, OTHER;

    static final DesktopPlatform CURRENT = fromName(System.getProperty("os.name"));

    static DesktopPlatform fromName(String name) {
        String os = name.toLowerCase(Locale.ROOT);
        if (os.startsWith("windows")) return WINDOWS;
        if (os.startsWith("mac") || os.equals("darwin")) return MAC;
        if (os.startsWith("linux")) return LINUX;
        return OTHER;
    }

    Path dataDirectory() {
        Path home = Path.of(System.getProperty("user.home"));
        return switch (this) {
            case WINDOWS -> directory("LOCALAPPDATA", home).resolve("LectureNotes");
            case MAC -> home.resolve("Library/Application Support/LectureNotes");
            case LINUX, OTHER -> directory("XDG_DATA_HOME", home.resolve(".local/share")).resolve("LectureNotes");
        };
    }

    private static Path directory(String variable, Path fallback) {
        String value = System.getenv(variable);
        if (value != null && !value.isBlank()) {
            try {
                Path path = Path.of(value);
                if (path.isAbsolute()) return path;
            } catch (InvalidPathException ignored) { }
        }
        return fallback;
    }

    String executableName(String name) {
        return this == WINDOWS ? name + ".exe" : name;
    }

    static Path configuredPath(String value, Path fallback) {
        if (value == null || value.isBlank()) return fallback;
        try { return Path.of(value.strip()).toAbsolutePath().normalize(); }
        catch (InvalidPathException error) { return fallback; }
    }

    Path findExecutable(String name) {
        // A Windows process can inherit the variable as "Path".
        String path = System.getenv("PATH");
        if (path == null) path = "";
        for (String entry : path.split(Pattern.quote(File.pathSeparator))) {
            if (entry.isBlank()) continue;
            try {
                Path directory = Path.of(entry);
                if (!directory.isAbsolute()) continue;
                Path candidate = directory.resolve(name);
                if (isExecutable(candidate)) return candidate.normalize();
            } catch (InvalidPathException ignored) { }
        }
        // A launcher opened from Finder may have only the system directories on PATH.
        if (this == MAC) {
            for (String directory : new String[] {"/opt/homebrew/bin", "/usr/local/bin", "/usr/bin"}) {
                Path candidate = Path.of(directory, name);
                if (isExecutable(candidate)) return candidate;
            }
        }
        return null;
    }

    static boolean isExecutable(Path candidate) {
        return Files.isRegularFile(candidate) && Files.isExecutable(candidate);
    }
}
