package ru.rainedev.raine.telegram;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Prepare a vertical story canvas without stretching the source picture. */
final class StoryVideo {
    record Prepared(Path path, double duration) {}

    static Prepared prepare(Path source) {
        Path output = null;
        try {
            output = Files.createTempFile("yukiko-story-", ".mp4");
            output.toFile().deleteOnExit();
            Process ffmpeg = new ProcessBuilder("ffmpeg", "-nostdin", "-v", "error", "-y",
                    "-i", source.toAbsolutePath().toString(),
                    "-vf", "scale=720:1280:force_original_aspect_ratio=decrease:force_divisible_by=2,"
                            + "pad=720:1280:(ow-iw)/2:(oh-ih)/2:black,setsar=1",
                    "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p",
                    "-c:a", "aac", "-movflags", "+faststart", output.toString())
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            if (!ffmpeg.waitFor(120, TimeUnit.SECONDS)) {
                ffmpeg.destroyForcibly();
                throw new IllegalStateException("Video preparation timed out");
            }
            if (ffmpeg.exitValue() != 0) throw new IllegalStateException("ffmpeg could not prepare the video");
            Process probe = new ProcessBuilder("ffprobe", "-v", "error", "-show_entries",
                    "format=duration", "-of", "json", output.toString()).start();
            if (!probe.waitFor(10, TimeUnit.SECONDS)) {
                probe.destroyForcibly();
                throw new IllegalStateException("Video duration check timed out");
            }
            double duration = new ObjectMapper().readTree(probe.getInputStream())
                    .path("format").path("duration").asDouble(0);
            if (probe.exitValue() != 0 || !Double.isFinite(duration) || duration <= 0) {
                throw new IllegalStateException("Could not determine prepared video duration");
            }
            return new Prepared(output, duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            delete(output);
            throw new IllegalStateException("Video preparation interrupted", e);
        } catch (IOException | RuntimeException e) {
            delete(output);
            throw new IllegalStateException("Could not prepare video story: " + e.getMessage(), e);
        }
    }

    static void delete(Path path) {
        if (path == null) return;
        try { Files.deleteIfExists(path); } catch (IOException ignored) { }
    }

    private StoryVideo() {}
}
