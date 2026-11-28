package ru.rainedev.raine.browser;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Random;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import ru.rainedev.raine.config.Config;
import ru.rainedev.raine.core.Toolbox;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.llm.OpenAiCompatibleClient;
import ru.rainedev.raine.prompt.Prompts;
import ru.rainedev.raine.speech.SpeechToText;
import ru.rainedev.raine.vision.Vision;

/** Explicitly requested live run; uses the real configured browser profile and network. */
@Tag("integration")
@Timeout(value = 20, unit = TimeUnit.MINUTES)
class PersonalFeedChallengeIntegrationTest {
    @Test
    void watchUntilChallengeAndContinue() {
        var config = Config.load();
        var model = new OpenAiCompatibleClient(config.llm(), config.embedding());
        var prompts = new Prompts(config.promptsDir(), config.character());
        var vision = config.vision().enabled() ? new Vision(model, prompts, config.vision().cacheDir(),
                config.vision().model(), config.vision().cheapModel(), config.character().name()) : null;
        try (var browser = new Browser(config.browser())) {
            var browserTools = new BrowserTools(browser, new HumanInput(new Random()), vision,
                    Path.of("data/browser/bookmarks.md"), config.camera().gallery(),
                    config.browser().screenshots(), config.browser().pixelCoordinates());
            browserTools.hearing(new SpeechToText(config.hearing()));
            var toolbox = new Toolbox(); browserTools.tools().forEach(toolbox::add);
            var history = new ArrayList<Message>();
            boolean challengeSeen = false;
            boolean successSeen = false;
            boolean watchedAfterSuccess = false;
            history.add(Message.user("Открой https://www.tiktok.com/ в своём обычном браузере. "
                    + "Смотри рекомендации через browser_watch и листай ролики, пока не появится проверка. "
                    + "Когда она появится, попробуй выполнить её, не закрывая окно вместо решения. "
                    + "После каждого действия проверяй, что реально изменилось; если страница не приняла действие, не утверждай успех. "
                    + "После успешной проверки продолжи просмотр и снова используй browser_watch. "
                    + "Если не получилось, остановись и честно опиши, что видела и что не сработало. "
                    + "В конце отдельно скажи, появилась ли проверка, пройдена ли она, и удалось ли увидеть и услышать ролик после неё."));
            for (int step = 1; step <= 24; step++) {
                System.out.println("[FEED] STEP " + step);
                var response = model.chat(prompts.conversation(), history, toolbox.asJson());
                if (response.toolCalls().isEmpty()) {
                    System.out.println("[FEED] FINAL " + response.text());
                    org.junit.jupiter.api.Assertions.assertTrue(challengeSeen, "Проверка не появилась: сценарий не был проверен");
                    org.junit.jupiter.api.Assertions.assertTrue(successSeen, "Нет подтверждённого сообщения об успешной проверке");
                    org.junit.jupiter.api.Assertions.assertTrue(watchedAfterSuccess, "Просмотр после подтверждённой проверки не выполнен");
                    return;
                }
                history.add(response.firstMessage().orElseThrow());
                for (var call : response.toolCalls()) System.out.println("[FEED] CALL " + call.name() + " " + call.arguments());
                var results = toolbox.invoke(response.toolCalls());
                for (int index = 0; index < results.size(); index++) {
                    var result = results.get(index);
                    history.add(result);
                    System.out.println("[FEED] RESULT " + result.content());
                    System.out.println("[FEED] IMAGES " + result.attachmentsOrEmpty().size());
                    String text = result.content() == null ? "" : result.content().toLowerCase(java.util.Locale.ROOT);
                    if (text.contains("передвиньте ползунок") || text.contains("captcha_session_timeout")
                            || text.contains("верификация") || text.contains("verify to continue")) challengeSeen = true;
                    // Require explicit visible success; disappearance or the model's claim is not proof.
                    if (challengeSeen && (text.contains("verification successful") || text.contains("проверка пройдена")
                            || text.contains("verification succeeded"))) successSeen = true;
                    if (successSeen && response.toolCalls().get(index).name().equals("browser_watch")
                            && text.contains("<video transcription>")) watchedAfterSuccess = true;
                }
                int kept = 0;
                for (int i = history.size() - 1; i >= 0; i--) {
                    if (!history.get(i).attachmentsOrEmpty().isEmpty() && ++kept > 4)
                        history.set(i, history.get(i).withoutAttachments());
                }
            }
            System.out.println("[FEED] STOP: 24-step limit reached without a final answer.");
            org.junit.jupiter.api.Assertions.fail("Достигнут лимит шагов без завершённого сценария");
        }
    }
}
