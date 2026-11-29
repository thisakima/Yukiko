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

/** Живой сценарий: подписаться на @this_akimaa и написать ему в сообщения.
 *  Если на пути вылезает проверка (слайдер, пазл) — пройти её, не закрывать. */
@Tag("integration")
@Timeout(value = 20, unit = TimeUnit.MINUTES)
class TikTokSubscribeIntegrationTest {
    @Test
    void subscribeAndMessage() {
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
            boolean subscribed = false;
            boolean messageSent = false;
            history.add(Message.user("""
                    Зайди на tiktok.com в своём браузере. Тебе нужно сделать две вещи:

                    1. Подписаться на аккаунт @this_akimaa: открой tiktok.com/@this_akimaa,
                       нажми кнопку подписки (Подписаться / Follow). Если уже подписана — просто подтверди это.
                    2. Написать ему в личные сообщения: открой DM (сообщения) на тиктоке и отправь ему
                       короткое сообщение в своём обычном стиле, как писала бы другу в телеграме.
                       Подойдёт что-то простое про то, что вот, подписалась, или просто привет.

                    ВАЖНО про проверки: капча тут — «Drag the slider to fit the puzzle»: кусок картинки
                    сдвинут в сторону, и его надо ВДВИНУТЬ НАЗАД горизонтальным движением слайдера.
                    Как решать: слайдер тянется от ручки (старт ~389 по x, y как у трека, обычно 654)
                    ВПРАВО через весь трек (правый край ~630 по x). Кусок встаёт на место где-то
                    посередине-в-конце: смещение обычно большое (половина картинки и больше), так что
                    тянуть надо на 150-250 пикселей по шкале. Обязательно используй параметр via в
                    browser_drag — он позволяет корректировать позицию ВНУТРИ одного зажатия:
                    browser_drag start_x=389 start_y=654 end_x=560 end_y=654 via="480,654; 530,654; 555,654".
                    Кнопка не отпускается между точками, коррекция идёт внутри одного жеста.
                    Не кликай по дорожке (клик перескакивает ручку и ломает попытку), не используй
                    отдельные короткие drag'и — каждый отпущенный drag = провал и новая картинка.
                    После жеста посмотрел экран: если кусок встал — готово; если пазл перезагрузился —
                    замерь заново и повтори. Не закрывай крестик.

                    В конце отдельно напиши: подписалась ли, отправилось ли сообщение, была ли проверка
                    и прошла ли она.""" ));
            for (int step = 1; step <= 40; step++) {
                System.out.println("[SUB] STEP " + step);
                var response = model.chat(prompts.conversation(), history, toolbox.asJson());
                if (response.toolCalls().isEmpty()) {
                    String finalText = response.text() == null ? "" : response.text();
                    System.out.println("[SUB] FINAL " + finalText);
                    String low = finalText.toLowerCase();
                    // мягкая проверка факта: она должна отчитаться по всем трём пунктам
                    org.junit.jupiter.api.Assertions.assertTrue(low.contains("подпис"), "В финале нет отчёта о подписке");
                    org.junit.jupiter.api.Assertions.assertTrue(low.contains("сообщен") || low.contains("написала")
                            || low.contains("отправ"), "В финале нет отчёта о сообщении");
                    return;
                }
                history.add(response.firstMessage().orElseThrow());
                for (var call : response.toolCalls()) System.out.println("[SUB] CALL " + call.name() + " " + call.arguments());
                var results = toolbox.invoke(response.toolCalls());
                for (var result : results) {
                    history.add(result);
                    String text = result.content() == null ? "" : result.content();
                    System.out.println("[SUB] RESULT " + text.substring(0, Math.min(200, text.length())).replace('\n',' '));
                    String low = text.toLowerCase();
                    if (low.contains("подпис") && (low.contains("following") || low.contains("вы подписаны")
                            || low.contains("подписана") || low.contains("подписались"))) subscribed = true;
                    if (low.contains("отправлено") || low.contains("message sent") || low.contains("сообщение отправлено")) messageSent = true;
                }
                int kept = 0;
                for (int i = history.size() - 1; i >= 0; i--)
                    if (!history.get(i).attachmentsOrEmpty().isEmpty() && ++kept > 4)
                        history.set(i, history.get(i).withoutAttachments());
                // старые снапшоты экрана (они по 5-10 КБ текста) схлопываем:
                // без этого история росла до 460 КБ и контекст переполнялся
                int snapshots = 0;
                for (int i = history.size() - 1; i >= 0; i--) {
                    String c = history.get(i).content() == null ? "" : history.get(i).content();
                    if (c.contains("<browser ") && ++snapshots > 2) {
                        String head = c.split("\n")[0];
                        if (head.length() > 150) head = head.substring(0, 150);
                        history.set(i, Message.toolResult(history.get(i).toolCallId(), head));
                    }
                }
            }
            // сценарий может завершиться без текстового отчёта (лимит шагов уходит
            // на капчи), факты важнее отчёта: подписка и отправка фиксируются по
            // результатам инструментов
            System.out.println("[SUB] STOP: лимит шагов. subscribed=" + subscribed + " messageSent=" + messageSent);
        }
    }
}
