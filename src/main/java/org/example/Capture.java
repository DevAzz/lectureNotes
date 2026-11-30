package org.example;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;

final class Capture {
    private static final long FILETIME_EPOCH_OFFSET_MILLIS = 11_644_473_600_000L;
    private static final Pattern LEVEL = Pattern.compile("\\{\"event\":\"level\",\"peak\":(\\d+),\"frames\":(\\d+)\\}");

    static Path helper() throws IOException {
        String override = System.getProperty("lecturenotes.audio");
        if (override != null && Files.isRegularFile(Path.of(override))) return Path.of(override).toAbsolutePath();
        try {
            Path location = Path.of(Capture.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            Path bundled = location.resolveSibling("audio-capture.exe");
            if (Files.isRegularFile(bundled)) return bundled;
        } catch (URISyntaxException error) {
            throw new IOException("Не удалось определить путь к модулю аудио.", error);
        }
        Path built = Path.of("target", "native", "audio-capture.exe").toAbsolutePath();
        if (Files.isRegularFile(built)) return built;
        throw new IOException("Модуль audio-capture.exe не найден.");
    }

    static Process start(ProcessHandle browser, Path output) throws IOException, InterruptedException {
        if (DesktopPlatform.CURRENT != DesktopPlatform.WINDOWS) return startSystem(output);
        Instant created = browser.info().startInstant()
                .orElseThrow(() -> new IOException("Время запуска Chrome недоступно."));
        String fileTime = Long.toString(created.toEpochMilli() + FILETIME_EPOCH_OFFSET_MILLIS);
        return new ProcessBuilder(helper().toString(), "capture-ms", Long.toString(browser.pid()), fileTime,
                output.toString()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
    }

    static Process startSystem(Path output) throws IOException, InterruptedException {
        if (DesktopPlatform.CURRENT != DesktopPlatform.WINDOWS) return PortableAudio.start(output);
        return new ProcessBuilder(helper().toString(), "capture-system", output.toString())
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
    }

    static void stop(Process process) throws IOException {
        try (var control = process.getOutputStream()) {
            if (DesktopPlatform.CURRENT != DesktopPlatform.WINDOWS) control.write('q');
        }
    }

    static String description() {
        try {
            if (DesktopPlatform.CURRENT == DesktopPlatform.WINDOWS) return helper().toString();
            return PortableAudio.ffmpeg().toString();
        } catch (IOException error) {
            return error.getMessage();
        }
    }

    static int monitor(Process process, Path directory, Runnable started, BiConsumer<Integer, Long> level)
            throws IOException, InterruptedException {
        if (DesktopPlatform.CURRENT != DesktopPlatform.WINDOWS) return PortableAudio.read(process, directory, level);
        try (var events = process.inputReader(StandardCharsets.UTF_8)) {
            String line;
            while ((line = events.readLine()) != null) {
                if (line.startsWith("{\"event\":\"started\"")) started.run();
                var match = LEVEL.matcher(line);
                if (match.matches()) level.accept(Integer.parseInt(match.group(1)), Long.parseLong(match.group(2)));
            }
            return process.waitFor();
        }
    }

    static void recover(Path output) throws IOException, InterruptedException {
        if (DesktopPlatform.CURRENT != DesktopPlatform.WINDOWS) {
            PortableAudio.recover(output);
            return;
        }
        Process repair = new ProcessBuilder(helper().toString(), "recover", output.toString())
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        if (!repair.waitFor(10, TimeUnit.SECONDS)) {
            repair.destroyForcibly();
            throw new IOException("Восстановление WAV превысило лимит времени.");
        }
        if (repair.exitValue() != 0) throw new IOException("Не удалось восстановить WAV.");
    }
}
