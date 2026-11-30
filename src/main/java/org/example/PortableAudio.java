package org.example;

import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

final class PortableAudio {
    private static final int RATE = Recording.SAMPLE_RATE;
    private static final int FRAME_BYTES = Recording.FRAME_BYTES;
    private static final int CHUNK_BYTES = 60 * RATE * FRAME_BYTES;
    private static final long GIB = 1024L * 1024 * 1024;

    static Path ffmpeg() throws IOException {
        Path executable = DesktopPlatform.CURRENT.findExecutable("ffmpeg");
        if (executable == null) throw new IOException("Установите FFmpeg и сделайте его доступным в PATH.");
        return executable;
    }

    static String sourceHint() {
        return DesktopPlatform.CURRENT == DesktopPlatform.MAC
                ? "Проверьте виртуальный аудиовход BlackHole и разрешение на доступ к аудиовходу для приложения."
                : "Проверьте, что выбран выход звука и запущен PulseAudio или PipeWire с pipewire-pulse.";
    }

    static Process start(Path directory) throws IOException, InterruptedException {
        Path executable = ffmpeg();
        String device = System.getenv("LECTURENOTES_AUDIO_SOURCE");
        String format;
        String source;
        switch (DesktopPlatform.CURRENT) {
            case LINUX -> {
                format = "pulse";
                source = device == null || device.isBlank() ? defaultPulseMonitor() : device;
            }
            case MAC -> {
                format = "avfoundation";
                source = "none:" + (device == null || device.isBlank() ? "BlackHole 2ch" : device);
            }
            default -> throw new IOException("Запись звука на этой операционной системе недоступна.");
        }
        if (Files.getFileStore(directory).getUsableSpace() < 5 * GIB) {
            throw new IOException("Для начала записи нужно не менее 5 ГиБ свободного места.");
        }
        var command = List.of(executable.toString(), "-hide_banner", "-loglevel", "error", "-stdin",
                "-f", format, "-i", source, "-map", "0:a:0", "-ar", Integer.toString(RATE), "-ac", "2",
                "-c:a", "pcm_s16le", "-f", "s16le", "pipe:1");
        return new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
    }

    private static String defaultPulseMonitor() throws IOException, InterruptedException {
        Path pactl = DesktopPlatform.CURRENT.findExecutable("pactl");
        if (pactl == null) throw new IOException("Установите pactl для определения системного аудиовыхода.");
        Process process = new ProcessBuilder(pactl.toString(), "get-default-sink")
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try (var output = process.getInputStream()) {
            if (process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0) {
                String sink = new String(output.readNBytes(4_096), StandardCharsets.UTF_8).strip();
                if (!sink.isEmpty()) return sink + ".monitor";
            }
            throw new IOException(sourceHint());
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    static int read(Process process, Path directory, BiConsumer<Integer, Long> level)
            throws IOException, InterruptedException {
        var started = new CountDownLatch(1);
        Thread.startVirtualThread(() -> {
            try {
                if (!started.await(15, TimeUnit.SECONDS)) process.destroyForcibly();
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
        });
        try (var input = process.getInputStream()) {
            writeChunks(input, directory, (peak, frames) -> {
                started.countDown();
                level.accept(peak, frames);
            });
            if (!process.waitFor(5, TimeUnit.SECONDS)) throw new IOException("FFmpeg не завершил захват звука.");
            return process.exitValue();
        } finally {
            started.countDown();
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    static void writeChunks(InputStream input, Path directory, BiConsumer<Integer, Long> level) throws IOException {
        var storage = Files.getFileStore(directory);
        byte[] buffer = new byte[RATE * FRAME_BYTES / 5];
        long frames = 0;
        for (int sequence = 0; ; sequence++) {
            int count = input.readNBytes(buffer, 0, buffer.length);
            if (count < FRAME_BYTES) return;
            String name = String.format(Locale.ROOT, "%05d-%012d.wav", sequence, frames);
            Path output = directory.resolve(name);
            Path partial = directory.resolve(name + ".part");
            Files.createFile(partial);
            int bytes = 0;
            try (var chunk = new RandomAccessFile(partial.toFile(), "rw")) {
                writeHeader(chunk, 0);
                while (count >= FRAME_BYTES) {
                    int aligned = count - count % FRAME_BYTES;
                    chunk.write(buffer, 0, aligned);
                    bytes += aligned;
                    frames += aligned / FRAME_BYTES;
                    level.accept(peak(buffer, aligned), frames);
                    if (storage.getUsableSpace() < GIB) throw new IOException("На диске осталось менее 1 ГиБ.");
                    if (bytes == CHUNK_BYTES || count < buffer.length) break;
                    count = input.readNBytes(buffer, 0, buffer.length);
                }
                writeHeader(chunk, bytes);
                chunk.getChannel().force(true);
            }
            Files.move(partial, output);
            if (bytes < CHUNK_BYTES) return;
        }
    }

    static void recover(Path directory) throws IOException {
        for (var chunk : new Recording(directory).liveChunks()) {
            Path partial = chunk.path();
            if (!chunk.partialFile() || !Files.isRegularFile(partial, LinkOption.NOFOLLOW_LINKS)) continue;
            try (var file = new RandomAccessFile(partial.toFile(), "rw")) {
                if (file.readInt() != 0x52494646) continue; // RIFF
                file.seek(8);
                if (file.readInt() != 0x57415645) continue; // WAVE
                int bytes = (int) Math.min(CHUNK_BYTES, chunk.frames() * FRAME_BYTES);
                file.setLength(Recording.HEADER_BYTES + bytes);
                writeHeader(file, bytes);
                file.getChannel().force(true);
            }
            String name = partial.getFileName().toString();
            Files.move(partial, partial.resolveSibling(name.substring(0, name.length() - ".part".length())));
        }
    }

    private static int peak(byte[] data, int size) {
        int peak = 0;
        for (int offset = 0; offset < size; offset += 2) {
            int sample = (short) ((data[offset] & 255) | (data[offset + 1] << 8));
            peak = Math.max(peak, Math.abs(sample));
        }
        return peak;
    }

    private static void writeHeader(RandomAccessFile file, int length) throws IOException {
        var header = ByteBuffer.allocate(Recording.HEADER_BYTES).order(ByteOrder.LITTLE_ENDIAN)
                .put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(36 + length)
                .put("WAVEfmt ".getBytes(StandardCharsets.US_ASCII)).putInt(16)
                .putShort((short) 1).putShort((short) 2).putInt(RATE).putInt(RATE * FRAME_BYTES)
                .putShort((short) FRAME_BYTES).putShort((short) 16)
                .put("data".getBytes(StandardCharsets.US_ASCII)).putInt(length);
        file.seek(0);
        file.write(header.array());
    }
}
