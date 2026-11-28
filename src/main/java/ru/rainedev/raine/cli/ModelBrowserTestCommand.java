package ru.rainedev.raine.cli;

import ru.rainedev.raine.browser.Browser;
import ru.rainedev.raine.browser.BrowserTools;
import ru.rainedev.raine.browser.HumanInput;
import ru.rainedev.raine.config.Config;
import ru.rainedev.raine.core.LifeLoop;
import ru.rainedev.raine.core.Mood;
import ru.rainedev.raine.core.PhraseCollector;
import ru.rainedev.raine.core.Rest;
import ru.rainedev.raine.core.Surroundings;
import ru.rainedev.raine.core.Toolbox;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.OpenAiCompatibleClient;
import ru.rainedev.raine.memory.Diary;
import ru.rainedev.raine.memory.DiaryMemory;
import ru.rainedev.raine.memory.WorkingMemory;
import ru.rainedev.raine.prompt.Prompts;
import ru.rainedev.raine.vision.Vision;

import java.nio.file.Path;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.random.RandomGenerator;

/**
 * Test the FULL model-driven browser flow:
 * - Starts LifeLoop (model-driven autonomous loop)
 * - Model gets ALL tools including browser
 * - Model decides to open browser and do something
 * - Runs for a few moments then shuts down
 *
 * Run: {@code ./gradlew run --args="model-browser-test"}
 */
public final class ModelBrowserTestCommand {

    private ModelBrowserTestCommand() {}

    public static void run(Config config) throws Exception {
        System.out.println("=== YUKIKO MODEL-DRIVEN BROWSER TEST ===");
        System.out.println("Starting full autonomous loop with model making browser decisions...");
        System.out.println("Model will decide when to open browser and what to do.");
        System.out.println("Running for ~3 moments then shutting down.");
        System.out.println();

        // Config
        LlmClient llm = new OpenAiCompatibleClient(config.llm(), config.embedding());

        // Prompts
        Prompts prompts = new Prompts(config.promptsDir(), config.character());
        Vision vision = config.vision().enabled() ? new Vision(llm, prompts, config.vision().cacheDir(),
                config.vision().model(), config.vision().cheapModel(), config.character().name()) : null;

        // Core components
        var random = new Random();
        var randomGen = RandomGenerator.getDefault();

        // Diary
        Diary diary = new Diary(config.diaryDir());
        diary.embedder(llm::embedding);

        // Memory
        WorkingMemory workingMemory = new WorkingMemory(config.workingMemoryFile(), llm, config.character().name());
        DiaryMemory diaryMemory = new DiaryMemory(diary, llm,
                config.diaryInjectionMaxLength(), config.diaryMinRelatedness());

        // Mood & residue
        Mood mood = new Mood(randomGen);
        var residue = new ru.rainedev.raine.core.EmotionalResidue(config.diaryDir().resolveSibling("emotional_residue.txt"));

        // Phrase collector
        PhraseCollector phraseCollector = new PhraseCollector(config.promptsDir().resolve("learned_phrases.txt"), 1L);

        // Surroundings
        Surroundings around = new Surroundings(config.around().enabled(), config.around().latitude(), config.around().longitude());

        // Rest
        Rest rest = new Rest(randomGen);

        // Browser
        Browser browser = null;
        if (config.browser().enabled()) {
            browser = new Browser(config.browser());
        }

        // Lockdown
        var lockdown = new ru.rainedev.raine.telegram.Lockdown(
                ru.rainedev.raine.telegram.Lockdown.Mode.of(config.lockdown()), config.ownerId());

        // Build tools (without Telegram)
        var tools = new ru.rainedev.raine.tools.TelegramTools(
                null, null, null, lockdown, null);

        // Always-available tools
        var always = new Toolbox();
        always.add(tools.chatList());
        always.add(tools.contactList());
        always.add(tools.saveContact());
        always.add(tools.searchChats());
        always.add(tools.openById());
        always.add(tools.findChat());
        always.add(tools.joinChat());
        always.add(tools.feel());
        always.add(tools.noteAboutPerson());

        // Browser tools: the whole set is always at hand, exactly as in RaineApp
        if (browser != null) {
            var humanInput = new HumanInput(randomGen);
            var browserTools = new BrowserTools(browser, humanInput, vision,
                    Path.of("data/browser/bookmarks.md"), config.camera().gallery(),
                    config.browser().screenshots(), config.browser().pixelCoordinates());
            browserTools.hearing(new ru.rainedev.raine.speech.SpeechToText(config.hearing()));
            always.add(browserTools.start(java.util.List.of()));
            browserTools.tools().forEach(always::add);
        }

        // LifeLoop
        LifeLoop loop = new LifeLoop(
                llm,
                prompts::conversation,
                (int) config.contextTokenLimit(),
                workingMemory,
                mood,
                residue,
                phraseCollector,
                around,
                () -> {
                    Toolbox all = new Toolbox();
                    always.all().forEach(all::add);
                    return all;
                });

        // Shutdown latch
        CountDownLatch shutdownLatch = new CountDownLatch(1);
        int[] moments = {0};

        loop.onMomentEnded(() -> {
            moments[0]++;
            System.out.println("\n=== MOMENT " + moments[0] + " COMPLETE ===");
            if (moments[0] >= 3) {
                System.out.println("Test complete (3 moments done). Shutting down...");
                loop.stop();
            }
        });

loop.transport(() -> true, () -> 1L, ignored -> {}, () -> "TEST MODE: No Telegram", () -> {});

        // Start loop in background
        Thread loopThread = Thread.ofVirtual().name("test-loop").start(() -> {
            try {
                loop.runLife(llm,
                        prompts::conversation,
                    (int) config.contextTokenLimit());
            } catch (Exception e) {
                System.err.println("Loop error: " + e.getMessage());
                e.printStackTrace();
            } finally {
                shutdownLatch.countDown();
            }
        });

        // Wait for completion or timeout
        boolean completed = shutdownLatch.await(5, TimeUnit.MINUTES);
        if (!completed) {
            System.out.println("Timeout - forcing shutdown");
            loop.stop();
        }

        if (browser != null) {
            browser.close();
        }

        System.out.println("\n=== TEST COMPLETE ===");
    }
}
