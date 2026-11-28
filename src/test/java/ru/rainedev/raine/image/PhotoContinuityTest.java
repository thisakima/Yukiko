package ru.rainedev.raine.image;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.rainedev.raine.config.Config;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.prompt.Prompts;

class PhotoContinuityTest {
    @TempDir Path dir;

    @Test
    void onlyAnExplicitChangeReplacesSavedClothesAndAccessories() {
        Path file = dir.resolve("outfit.json");
        var first = new OutfitStore(file, day("2026-11-24"));
        assertTrue(first.current().isEmpty());
        var college = first.change("cream knit cardigan and plaid skirt", "black bow, no glasses");

        var restarted = new OutfitStore(file, day("2026-11-25"));
        assertEquals(college, restarted.current().orElseThrow());
        assertThrows(IllegalArgumentException.class, () -> restarted.change(" ", "none"));
        assertEquals(college, restarted.current().orElseThrow());

        var home = restarted.change("dark hoodie and jeans", "none");
        assertEquals(home, first.current().orElseThrow());
        assertNotEquals(college.description(), home.description());
    }

    @Test
    void separateShotsAndRetakesUseTheSavedOutfitUntilItChanges() {
        var prompts = new Prompts(dir.resolve("prompts"), new Config.Character("Yukiko", "Yuki"));
        var inputs = new ArrayList<String>();
        var frames = new ArrayList<Boolean>();
        ImageClient images = new ImageClient() {
            @Override public boolean isAvailable() { return true; }
            @Override public byte[] generate(String positive, String negative, int w, int h, double cfg, int steps) {
                throw new AssertionError("Shot subject must reach the image backend");
            }
            @Override public byte[] generate(String positive, String negative, int w, int h, double cfg, int steps,
                                             boolean self) {
                inputs.add(positive);
                frames.add(self);
                assertEquals(768, w);
                assertEquals(1024, h);
                return new byte[]{(byte) 0xff, (byte) 0xd8, (byte) 0xff};
            }
        };
        LlmClient model = new LlmClient() {
            private int scene, review;
            @Override public String modelName() { return "test"; }
            @Override public double[] embedding(String input) { throw new UnsupportedOperationException(); }
            @Override public ChatResponse chat(String system, List<Message> history, JsonNode tools) {
                return new ChatResponse("id", "test", List.of(new ChatResponse.Choice(0,
                        Message.assistant("POSITIVE: scene " + ++scene + "\nNEGATIVE: clutter"), "stop")), null);
            }
            @Override public String describeImage(String model, String system, String context, byte[] image) {
                if (++review == 1) {
                    assertTrue(context.contains("black bow, no glasses"));
                    return "VERDICT: REJECT\nFEEDBACK: different accessories";
                }
                return "VERDICT: OK";
            }
        };

        var camera = new ImageGenerator(images, model, prompts, dir.resolve("gallery"), "Yukiko", "test", 2);
        var wardrobe = new OutfitStore(dir.resolve("outfit.json"));
        var college = wardrobe.change("cream cardigan and plaid skirt", "black bow, no glasses");
        camera.take(new ImageGenerator.Shot("By the classroom window", true, college.description()));
        camera.take(new ImageGenerator.Shot("In the college hallway", true, wardrobe.current().orElseThrow().description()));
        var home = wardrobe.change("dark hoodie and jeans", "none");
        camera.take(new ImageGenerator.Shot("At home", true, home.description()));
        camera.take(new ImageGenerator.Shot("The view through the window", false, ""));

        assertEquals(List.of(true, true, true, true, false), frames);
        String anchor = prompts.load("photo_style.md").split("# Style anchor", 2)[1].strip();
        assertTrue(inputs.stream().allMatch(prompt -> prompt.startsWith(anchor)));
        String identity = prompts.load("photo_identity.md");
        for (int i = 0; i < 3; i++) {
            assertTrue(inputs.get(i).contains(identity));
            assertTrue(inputs.get(i).contains(college.description()));
        }
        assertNotEquals(inputs.get(0), inputs.get(1));
        assertTrue(inputs.get(3).contains(identity));
        assertTrue(inputs.get(3).contains(home.description()));
        assertFalse(inputs.get(3).contains(college.description()));
        assertFalse(inputs.getLast().contains(identity));
        assertFalse(inputs.getLast().contains(home.description()));
    }

    @Test
    void configuredReferenceIsOnlySentToEditsForShotsWithTheCharacter() throws Exception {
        Path file = dir.resolve("reference.png");
        // магические байты PNG: теперь подлинность файла проверяется по ним
        Files.write(file, new byte[]{(byte) 0x89, 'P', 'N', 'G', 0x0D, 0x0A, 0x1A, 0x0A});
        var client = new OpenAiImageClient("https://example.invalid/v1", "test", List.of("image-model"), file);
        var portrait = client.buildRequest("portrait", "1024x1536", true);
        assertEquals("/v1/images/edits", portrait.uri().getPath());
        assertTrue(portrait.headers().firstValue("Content-Type").orElseThrow().startsWith("multipart/form-data;"));
        var scenery = client.buildRequest("scenery", "1024x1536", false);
        assertEquals("/v1/images/generations", scenery.uri().getPath());
        assertEquals("application/json", scenery.headers().firstValue("Content-Type").orElseThrow());
    }

    private static Clock day(String date) {
        return Clock.fixed(Instant.parse(date + "T12:00:00Z"), ZoneOffset.UTC);
    }
}
