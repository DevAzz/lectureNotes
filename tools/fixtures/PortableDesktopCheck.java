package org.example;

import javax.sound.sampled.AudioSystem;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

public final class PortableDesktopCheck {
    public static void main(String[] args) throws Exception {
        Path work = Files.createDirectories(Path.of(args[0])).toRealPath();
        require(DesktopPlatform.fromName("Windows 11") == DesktopPlatform.WINDOWS, "Windows detection");
        require(DesktopPlatform.fromName("Linux") == DesktopPlatform.LINUX, "Linux detection");
        require(DesktopPlatform.fromName("Mac OS X") == DesktopPlatform.MAC, "macOS detection");
        verifyWav(work);
        var options = List.of(args);
        if (options.contains("--secrets")) verifySecrets(work);
        if (options.contains("--audio")) verifyCapture(work);
        System.out.println("Desktop platform selection, PCM chunking, level meter and WAV recovery verified.");
    }

    private static void verifyWav(Path work) throws Exception {
        long framesPerChunk = 60L * Recording.SAMPLE_RATE;
        byte[] pcm = new byte[Math.toIntExact((framesPerChunk + 3) * Recording.FRAME_BYTES)];
        pcm[1] = (byte) 0x80;
        pcm[pcm.length - 3] = 1;
        Path recording = Files.createDirectory(work.resolve("wav"));
        var nonzeroPeaks = new ArrayList<Integer>();
        PortableAudio.writeChunks(new ByteArrayInputStream(pcm), recording, (peak, frames) -> {
            if (peak > 0) nonzeroPeaks.add(peak);
        });
        require(nonzeroPeaks.equals(List.of(32768, 256)), "signed 16-bit PCM peak detection");
        var chunks = new Recording(recording).chunks();
        require(chunks.size() == 2 && chunks.get(0).startFrame() == 0 && chunks.get(0).frames() == framesPerChunk
                && chunks.get(1).startFrame() == framesPerChunk && chunks.get(1).frames() == 3, "chunk rollover");
        Path last = chunks.get(1).path();
        try (var input = AudioSystem.getAudioInputStream(last.toFile())) {
            var format = input.getFormat();
            require(format.getChannels() == 2 && format.getSampleRate() == Recording.SAMPLE_RATE
                    && format.getSampleSizeInBits() == 16 && input.getFrameLength() == 3, "playable WAV header");
        }
        Path interrupted = Files.createDirectory(work.resolve("interrupted"));
        byte[] bytes = Files.readAllBytes(last);
        byte[] partial = Arrays.copyOf(bytes, bytes.length + 1);
        partial[4] = 36;
        Arrays.fill(partial, 40, 44, (byte) 0);
        Files.write(interrupted.resolve(last.getFileName() + ".part"), partial);
        PortableAudio.recover(interrupted);
        require(Files.mismatch(last, interrupted.resolve(last.getFileName())) == -1, "frame-aligned WAV repair");
    }

    private static void verifySecrets(Path work) throws Exception {
        boolean windows = DesktopPlatform.CURRENT == DesktopPlatform.WINDOWS;
        Path directory = LibraryLocation.forCurrentUser().defaultDirectory().resolve("secrets");
        if (!windows) require(directory.startsWith(work), "direct test keys to the test directory");

        String secret = "example-test-token";
        byte[] encrypted = InvitationSecret.protectText(secret);
        require(secret.equals(InvitationSecret.unprotectText(encrypted)), "secret round trip");
        require(!Arrays.equals(encrypted, InvitationSecret.protectText(secret)), "randomized encryption");
        if (!windows) {
            require(Files.getPosixFilePermissions(directory).equals(PosixFilePermissions.fromString("rwx------")),
                    "key directory permissions");
            require(Files.getPosixFilePermissions(directory.resolve("local.key"))
                    .equals(PosixFilePermissions.fromString("rw-------")), "key file permissions");
        }
        encrypted[encrypted.length - 1] ^= 1;
        try {
            InvitationSecret.unprotectText(encrypted);
            throw new AssertionError("modified secret accepted");
        } catch (IOException expected) { }
        System.out.println("Secret round trip and tamper detection verified.");
    }

    private static void verifyCapture(Path work) throws Exception {
        Path directory = Files.createDirectory(work.resolve("captured"));
        Process process = Capture.startSystem(directory);
        var signal = new CountDownLatch(1);
        var monitor = new FutureTask<>(() -> Capture.monitor(process, directory, () -> { }, (peak, frames) -> {
            if (peak > Recording.SILENCE_PEAK) signal.countDown();
        }));
        Thread.startVirtualThread(monitor);
        try {
            require(signal.await(15, TimeUnit.SECONDS), "no audio signal received");
            Capture.stop(process);
            require(monitor.get(10, TimeUnit.SECONDS) == 0, "successful capture stop");
            var chunks = new Recording(directory).chunks();
            require(!chunks.isEmpty() && !Recording.isDigitalSilence(chunks.getFirst().path()), "audible captured WAV");
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
        System.out.println("System audio capture and graceful stop verified.");
    }

    private static void require(boolean condition, String description) {
        if (!condition) throw new AssertionError(description);
    }
}
