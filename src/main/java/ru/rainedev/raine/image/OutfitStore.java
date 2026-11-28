package ru.rainedev.raine.image;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDate;
import java.util.Optional;
import ru.rainedev.raine.storage.AtomicFiles;

/** Current outfit is explicit character state, independent of conversation summaries. */
public final class OutfitStore {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Path file;
    private final Clock clock;

    public record Outfit(String date, String clothes, String accessories) {
        public String description() { return "Clothes: " + clothes + "\nAccessories and styling: " + accessories; }
        public String status() { return "Last changed: " + date + "\n" + description(); }
    }

    public OutfitStore(Path file) { this(file, Clock.systemDefaultZone()); }

    OutfitStore(Path file, Clock clock) {
        this.file = file;
        this.clock = clock;
    }

    public synchronized Optional<Outfit> current() {
        try {
            if (Files.notExists(file)) return Optional.empty();
            Outfit outfit = JSON.readValue(file.toFile(), Outfit.class);
            if (outfit == null || outfit.date() == null || outfit.clothes() == null || outfit.accessories() == null) {
                throw new IOException("Incomplete outfit state");
            }
            return Optional.of(outfit);
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read the saved outfit", e);
        }
    }

    public synchronized Outfit change(String clothes, String accessories) {
        Outfit outfit = new Outfit(LocalDate.now(clock).toString(), singleLine(clothes, 360), singleLine(accessories, 240));
        try {
            AtomicFiles.writeString(file, JSON.writeValueAsString(outfit));
            return outfit;
        } catch (IOException e) {
            throw new UncheckedIOException("Could not save the outfit", e);
        }
    }

    private static String singleLine(String text, int limit) {
        String value = text.strip();
        if (value.isBlank() || value.codePointCount(0, value.length()) > limit
                || value.codePoints().anyMatch(c -> Character.isISOControl(c) || c == '<' || c == '>')) {
            throw new IllegalArgumentException("Describe the outfit in one short line; use 'none' for no accessories.");
        }
        return value;
    }
}
