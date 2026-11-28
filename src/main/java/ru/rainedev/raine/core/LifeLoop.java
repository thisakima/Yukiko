package ru.rainedev.raine.core;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.llm.ToolCall;
import ru.rainedev.raine.memory.WorkingMemory;

/**
 * Жизненный цикл: она живёт свой день, а не реагирует на уведомления.
 * Каждая итерация — момент, когда она решает, что делать:
 * полистать браузер, зайти в Telegram, написать в дневник,
 * запостить сторис, поспать, почитать чаты, ничего не делать.
 * <p>
 * Уведомления из Telegram — просто контекст, а не драйвер.
 * Модель ВСЕГДА имеет все инструменты и САМА выбирает действие.
 */
public final class LifeLoop {

    private static final Logger log = LoggerFactory.getLogger(LifeLoop.class);

    /** Макс шагов за один "момент жизни" — страховка от зацикливания. */
    private static final int MAX_STEPS_PER_MOMENT = 30;

    /** После какого объёма «живого» разговора сокращать старые результаты инструментов. */
    private static final long COMPRESS_AFTER_TOKENS = 10_000;

    /** Пауза между моментами, если модель не выбрала wait/pause (сек). */
    private static final int IDLE_SECONDS_MIN = 30;
    private static final int IDLE_SECONDS_MAX = 300;

    private volatile boolean stopping;
    private final java.util.concurrent.CountDownLatch stopped = new java.util.concurrent.CountDownLatch(1);
    private volatile Thread lifeThread;
    private volatile List<Message> currentContext = new ArrayList<>();
    private volatile String latestContext = "";
    private volatile String phase = "initializing";
    private final java.util.concurrent.atomic.AtomicLong lastSentAt = new java.util.concurrent.atomic.AtomicLong();

    public String currentPhase() { return phase; }
    public long lastSentAt() { return lastSentAt.get(); }
    public void messageConfirmed(long timestamp) { lastSentAt.accumulateAndGet(timestamp, Math::max); }

    /**
     * Копилка «живых» сообщений момента (уведомления + ответы + результаты
     * инструментов) без неизменного префикса. Когда набирается достаточно,
     * разговор уходит в дневник — иначе долгая жизнь без перезапуска теряла бы
     * память до самого выключения.
     */
    private final List<Message> memoryAccumulator = new ArrayList<>();
    private static final int MEMORY_FLUSH_MESSAGES = 60;
    private int lastHeaderSize = 0;
    private final RecentActivity recentActivity = new RecentActivity();

    /** Параметры запуска: поток стартует только по явному start(), когда всё уже подключено. */
    private final LlmClient llm;
    private final java.util.function.Supplier<String> systemPrompt;
    private final int contextTokenLimit;

    /** Ссылки на компоненты для контекста. */
    private final WorkingMemory workingMemory;
    private final Mood mood;
    private final EmotionalResidue residue;
    private final PhraseCollector phraseCollector;
    private final Surroundings around;

    /** Очередь входящих уведомлений — просто копятся как контекст. */
    private final LinkedBlockingDeque<Notification> incoming = new LinkedBlockingDeque<>();

    /** Генерация транспорта (меняется при переподключении). */
    private volatile long transportGeneration = 0;

    /** Коллбэки для интеграции. */
    private java.util.function.BooleanSupplier transportAvailable = () -> true;
    private boolean offlineLife = true;
    private java.util.function.LongSupplier transportGen = () -> 0L;
    private java.util.function.LongConsumer bindGen = ignored -> {};
    private java.util.function.Supplier<String> deliveryFacts = () -> "";
    private Runnable onReconnect = () -> {};
    private java.util.function.Consumer<Notification> onNotificationHandled = n -> {};
    private java.util.function.BiConsumer<Notification, RuntimeException> onNotificationFailed = (n, e) -> {};
    private Runnable onMomentEnded = () -> {};
    private Runnable onContextOverflow = () -> {};

    /** Поставщик ВСЕХ инструментов для текущего момента. */
    private java.util.function.Supplier<Toolbox> toolProvider = () -> new Toolbox();

    /** Личный дневник: недавние страницы как материал для настроения и мыслей. */
    private java.util.function.Supplier<String> journalContext = () -> "";
    private java.util.function.Supplier<String> outfitContext = () -> "";

    /**
     * Напоминания, которым пора всплыть: обещания вернуться в чат, отложенные
     * ответы. Решает она сама — код только спрашивает, что уже созрело.
     */
    private java.util.function.Supplier<List<Notification>> reminders = List::of;
    private java.util.function.LongSupplier nextReminderMillis = () -> Long.MAX_VALUE;

    /**
     * Отдых между моментами: блокируется, пока она спит или отошла.
     * Зовётся в начале каждого момента — как maybeRest() в старом цикле.
     */
    private Runnable restTick = () -> {};

    /** Как разбудить её, если она спит (Rest.wakeUp), не запуская новый отдых. */
    private Runnable wakeHook = () -> {};

    public LifeLoop(LlmClient llm,
                    java.util.function.Supplier<String> systemPrompt,
                    int contextTokenLimit,
                    WorkingMemory workingMemory,
                    Mood mood,
                    EmotionalResidue residue,
                    PhraseCollector phraseCollector,
                    Surroundings around,
                    java.util.function.Supplier<Toolbox> toolProvider) {
        this.workingMemory = workingMemory;
        this.mood = mood;
        this.residue = residue;
        this.phraseCollector = phraseCollector;
        this.around = around;
        this.toolProvider = toolProvider;
        this.llm = llm;
        this.systemPrompt = systemPrompt;
        this.contextTokenLimit = contextTokenLimit;
    }

    /**
     * Запускает жизненный цикл. Зовётся ПОСЛЕ того, как все коллбэки
     * (transport, rest, journal, onMomentEnded) уже подключены —
     * иначе первый момент успел бы пройти на пустых настройках.
     */
    public synchronized void start() {
        if (lifeThread != null) {
            return;
        }
        lifeThread = Thread.ofVirtual().name("raine-life")
                .start(() -> runLife(llm, systemPrompt, contextTokenLimit));
    }

    /** Основной цикл жизни. */
    public void runLife(LlmClient llm, java.util.function.Supplier<String> systemPrompt, int contextTokenLimit) {
        // запоминаем поток, в котором реально крутится цикл: stop() должен уметь
        // его прервать, даже если цикл запустили не через start(), а напрямую
        // (так делает отладочная команда model-browser-test)
        lifeThread = Thread.currentThread();
        try {
            runMoments(llm, systemPrompt, contextTokenLimit);
        } finally {
            phase = "stopped";
            stopped.countDown();
        }
    }

    private void runMoments(LlmClient llm, java.util.function.Supplier<String> systemPrompt, int contextTokenLimit) {
        List<Notification> interruptedNotifications = new ArrayList<>();
        while (!stopping && !Thread.currentThread().isInterrupted()) {
            // уведомления этого момента вынесены наружу: если момент сорвётся,
            // их нужно передать в onNotificationFailed, чтобы не потерять молча
            List<Notification> snapshotNotifications = new ArrayList<>();
            try {
                // Отдых/сон перед моментом — если пришло время спать, поток ждёт здесь
                try {
                    restTick.run();
                } catch (RuntimeException e) {
                    log.debug("Ошибка в restTick: {}", e.getMessage());
                }
                if (stopping) return;

                boolean transportUp = transportAvailable.getAsBoolean();
                if (!transportUp && !offlineLife) {
                    phase = "offline";
                    Thread.sleep(1000);
                    continue;
                }
                long generation = transportGen.getAsLong();
                if (transportUp && generation != transportGeneration) {
                    log.debug("Transport generation changed");
                    // как в NotificationLoop: реакция на переподключение только
                    // когда связь действительно есть, иначе catchUp упадёт впустую
                    onReconnect.run();
                    if (!sameTransport(true, generation)) continue;
                    transportGeneration = generation;
                }
                bindGen.accept(generation);

                // Сначала поднимаем свежие входящие: ответ собеседника мог отменить напоминание.
                if (transportUp) {
                    try {
                        for (Notification reminder : reminders.get()) {
                            if (reminder != null) incoming.add(reminder);
                        }
                    } catch (RuntimeException e) {
                        log.debug("Напоминания не поднялись: {}", e.getMessage());
                    }
                }

                // собираем контекст для этого момента
                String system = systemPrompt.get();
                Toolbox tools = toolProvider.get();
                List<Message> snapshot = buildContext(transportUp, contextTokenLimit);
                currentContext = liveTail(snapshot);

                // finishing tools: модель сама решает, что закончила момент
                // и сколько ждать до следующего — код не назначает паузу за неё
                long[] waitSeconds = {-1};
                tools.add(Tool.named("wait")
                        .describedAs("Stop for now and decide when to live again. Use it when there's "
                                + "nothing you want to do right now. Pass minutes for how long to wait "
                                + "(0 = the moment just ends and you'll be back shortly).")
                        .optionalInteger("minutes", "How long to wait before your next moment, in minutes")
                        .build(arguments -> {
                            waitSeconds[0] = waitDurationSeconds(arguments);
                            return "Resting.";
                        }));
                tools.add(Tool.named("pause")
                        .describedAs("Pause activity for now, same as #wait.")
                        .optionalInteger("minutes", "How long to pause, in minutes")
                        .build(arguments -> {
                            waitSeconds[0] = waitDurationSeconds(arguments);
                            return "Paused.";
                        }));

                // модель живёт момент
                boolean momentDone = false;
                // «был ли реальный разговор»: пришли уведомления или она
                // что-то сделала инструментами. Простое размышление в тишине
                // в дневник не копим — иначе память забьётся болтовнёй с собой.
                boolean hadActivity = false;
                boolean usedTools = false;
                boolean transportChanged = false;
                int step = 0;
                try {
                for (; step < MAX_STEPS_PER_MOMENT && !momentDone; step++) {
                    if (stopping) break;
                    transportChanged = !sameTransport(transportUp, generation);
                    if (transportChanged) break;
                    if (estimatedTokens(snapshot.subList(lastHeaderSize, snapshot.size())) >= contextTokenLimit) break;

                    if (appendNotifications(snapshot, snapshotNotifications, tools, interruptedNotifications, transportUp)) {
                        hadActivity = true;
                        currentContext = liveTail(snapshot);
                    }

                    phase = "thinking";
                    var toolSchema = tools.asJson();
                    // Один и тот же бюджет модели для браузера, Telegram и остальных действий.
                    ChatResponse response = llm.chat(system, snapshot, toolSchema);
                    transportChanged = !sameTransport(transportUp, generation);
                    if (stopping || transportChanged) break;
                    if (response.truncated()) {
                        // A truncated tool call may contain only part of its intended arguments.
                        snapshot.add(Message.user("Your previous response was cut off and no actions from it ran. "
                                + "Choose one next step with complete arguments."));
                        currentContext = liveTail(snapshot);
                        continue;
                    }
                    List<ToolCall> calls = response.toolCalls();
                    if (response.text() != null && !response.text().isBlank()) {
                        if (refusal(response.text())) {
                            // Провайдер отказался отвечать на содержимое. Это не
                            // «мысль»: в контекст её класть нельзя — она отравит
                            // следующие шаги, а повтор в том же моменте упрётся
                            // в тот же отказ. Заканчиваем момент, следующий
                            // начнётся с чистого контекста.
                            log.info("Провайдер отказался отвечать на этот контекст — пропускаю момент");
                            momentDone = true;
                            break;
                        }
                        log.info("Мысли: {}", response.text().strip());
                        latestContext = response.text().strip();
                    }
                    if (!calls.isEmpty()) {
                        log.info("Действия: {}", calls.stream().map(ToolCall::name).toList());
                    }

                    if (calls.isEmpty()) {
                        if (response.text() == null || response.text().isBlank()) {
                            // ни мысли, ни действия: провайдер вернул пустоту. Пустую
                            // реплику в контекст не кладём — просим ответить заново,
                            // иначе следующий шаг буксует на том же месте
                            log.info("Модель вернула пустый ответ — прошу ответить заново");
                            snapshot.add(Message.user("Your last reply came back empty. Try again: either one tool call "
                                    + "for your next step, or, if there's nothing more to do, your final answer."));
                            currentContext = liveTail(snapshot);
                            continue;
                        }
                        // модель просто подумала — продолжаем момент
                        snapshot.add(Message.assistant(response.text()));
                        currentContext = liveTail(snapshot);
                        continue;
                    }

                    List<Message> results;
                    try {
                        phase = "acting";
                        results = tools.invoke(calls, appeared -> tools.add(appeared),
                                () -> !stopping && sameTransport(transportUp, generation),
                                () -> waitSeconds[0] >= 0);
                    } catch (Toolbox.PartialFailure e) {
                        snapshot.add(response.firstMessage().orElseThrow());
                        snapshot.addAll(e.results());
                        trimContext(snapshot);
                        usedTools = true;
                        hadActivity = true;
                        snapshot.add(Message.user("Earlier successful actions have already happened. Do not repeat them. " + e.getMessage()));
                        currentContext = liveTail(snapshot);
                        continue;
                    } catch (LowQualityException e) {
                        log.info("Ответ низкого качества, пробуем иначе: {}", e.getMessage());
                        snapshot.add(Message.user(e.getMessage()));
                        currentContext = liveTail(snapshot);
                        continue;
                    }

                    // обрабатываем результаты
                    snapshot.add(response.firstMessage().orElseThrow());
                    snapshot.addAll(results);
                    trimContext(snapshot);
                    usedTools |= calls.stream().anyMatch(call -> !Toolbox.FINISHING.contains(call.name()));
                    hadActivity |= usedTools;
                    currentContext = liveTail(snapshot);

                    // проверяем: закончила ли она момент (wait/pause)
                    momentDone = waitSeconds[0] >= 0;
                }
                } finally {
                    if (usedTools) recentActivity.add(liveTail(snapshot));
                    try {
                        onMomentEnded.run();
                    } catch (RuntimeException e) {
                        log.warn("Не удалось завершить работу инструментов текущего момента", e);
                    }
                }

                transportChanged |= !sameTransport(transportUp, generation);
                if (transportChanged) {
                    // Вернём только уведомления: старые вызовы инструментов не повторяем.
                    interruptedNotifications.addAll(snapshotNotifications);
                } else if (!stopping) {
                    for (Notification n : snapshotNotifications) onNotificationHandled.accept(n);
                }
                snapshotNotifications.clear();

                // копим «живой» хвост момента (уведомления + ответы + результаты
                // инструментов, без системного промпта) в долгую память. При
                // достаточном объёме сбрасываем в дневник — иначе долгая жизнь
                // без перезапуска теряла бы память до самого выключения.
                // Пустые «подумала про себя» моменты не копим.
                List<Message> tail = liveTail(snapshot);
                long liveTokens = estimatedTokens(tail);
                boolean contextLimitReached = liveTokens >= contextTokenLimit;
                if (contextLimitReached) {
                    log.info("Разговор момента дорос до {} токенов (предел {})", liveTokens, contextTokenLimit);
                }
                boolean flush = false;
                synchronized (memoryAccumulator) {
                    if (hadActivity && !tail.isEmpty()) {
                        // в памяти текст: снимки экрана пересказу не нужны, а места занимают много
                        for (Message message : tail) {
                            memoryAccumulator.add(message.withoutAttachments());
                        }
                        flush = memoryAccumulator.size() >= MEMORY_FLUSH_MESSAGES
                                || estimatedTokens(memoryAccumulator) >= contextTokenLimit;
                    }
                    // хвост момента уже в копилке (или его не было): держать его
                    // ещё и в currentContext нельзя — иначе попадёт в память дважды
                    currentContext = new ArrayList<>();
                }
                if (flush && !stopping) {
                    // rememberConversation берёт loop.context() (= накопленное)
                    // и сам очищает контекст после сохранения
                    onContextOverflow.run();
                }

                // Активный момент, упёршийся в лимит, продолжается с новым контекстом.
                // Для явного ожидания используем выбранную длительность.
                if (stopping) break;
                phase = "waiting";
                long idleSec;
                if (transportChanged) {
                    continue;
                } else if (waitSeconds[0] >= 0) {
                    idleSec = Math.max(60, waitSeconds[0]);
                } else if (usedTools && (step >= MAX_STEPS_PER_MOMENT || contextLimitReached)) {
                    idleSec = 1;
                } else {
                    idleSec = java.util.concurrent.ThreadLocalRandom.current().nextInt(IDLE_SECONDS_MIN, IDLE_SECONDS_MAX + 1);
                }
                long idleMillis = idleSec * 1000;
                if (transportAvailable.getAsBoolean()) idleMillis = Math.min(idleMillis, nextReminderMillis.getAsLong());
                waitForNextMoment(idleMillis, transportUp, generation);

            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                // остановка не должна терять неразобранные входящие: отдаём их
                // в обработчик сбоя — как при обычной ошибке момента
                for (Notification n : snapshotNotifications) {
                    try {
                        onNotificationFailed.accept(n, new RuntimeException("Interrupted", e));
                    } catch (RuntimeException ignored) {
                        log.debug("Обработчик сбоя уведомления тоже упал: {}", ignored.getMessage());
                    }
                }
                snapshotNotifications.clear();
                return;
            } catch (RuntimeException e) {
                phase = "error";
                log.error("Ошибка в жизненном цикле", e);
                // момент сорвался: не теряем входящие молча — отдаём их в обработчик
                // сбоя (RaineApp сохраняет их в pending, чтобы разобрать позже)
                for (Notification n : snapshotNotifications) {
                    try {
                        onNotificationFailed.accept(n, e);
                    } catch (RuntimeException ignored) {
                        log.debug("Обработчик сбоя уведомления тоже упал: {}", ignored.getMessage());
                    }
                }
                if (stopping) return;
                try {
                    Thread.sleep(Duration.ofSeconds(10));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private boolean sameTransport(boolean up, long generation) {
        return transportAvailable.getAsBoolean() == up && (!up || transportGen.getAsLong() == generation);
    }

    private void waitForNextMoment(long idleMillis, boolean transportUp, long generation) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0, idleMillis));
        while (!stopping && sameTransport(transportUp, generation)) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) return;
            Notification next = incoming.poll(Math.min(remaining, TimeUnit.SECONDS.toNanos(1)), TimeUnit.NANOSECONDS);
            if (next != null) {
                incoming.addFirst(next);
                return;
            }
        }
    }

    private static long waitDurationSeconds(com.fasterxml.jackson.databind.JsonNode arguments) {
        long minutes = !arguments.has("minutes") ? 0 : Numbers.longAt(arguments, "minutes")
                .orElseThrow(() -> new IllegalArgumentException("minutes must be a whole number"));
        // wait без минут = «минуту-другую и вернусь», а не «спрашивай меня
        // каждую секунду»: минимум защищает и счёт поставщика, и от вида
        // автоматизации, которую Telegram не прощает
        return Math.clamp(minutes, 1, 24 * 60) * 60;
    }

    /**
     * Отказ провайдера по политике содержимого. Приходит обычным текстом с
     * кодом 200, поэтому без проверки он уходит в контекст как «мысль».
     */
    static boolean refusal(String text) {
        if (text == null) {
            return false;
        }
        String lower = text.toLowerCase();
        return lower.contains("prohibited use policy")
                || lower.contains("could not be submitted")
                || lower.contains("prompt contains sensitive words");
    }

    /**
     * Сокращает старые результаты инструментов: последние четыре остаются
     * целыми, всё, что раньше и длиннее — обрезается. Разговор от этого не
     * теряет нить (важно, что было только что), но перестаёт расти линейно.
     */
    static void compressOldToolResults(List<Message> snapshot) {
        final String marker = "\n…[старый результат сокращён]";
        int seen = 0;
        for (int i = snapshot.size() - 1; i >= 0; i--) {
            Message message = snapshot.get(i);
            if (message.role() != Message.Role.TOOL) {
                continue;
            }
            seen++;
            if (seen <= 4) {
                continue;
            }
            String content = message.content();
            if (content != null && content.length() > 1200 && !content.endsWith(marker)) {
                snapshot.set(i, message.withContent(content.substring(0, 1200) + marker));
            }
        }
    }

    /**
     * Держит «живой» хвост момента в границах: последние снимки экрана
     * остаются с картинкой, старые остаются только текстом, а длинные
     * результаты инструментов сокращаются.
     * <p>
     * Длинный заход в браузере копит огромные снимки страниц: каждый следующий
     * запрос тащит их все, и он растёт до сотен килобайт. Важны последние,
     * а не то, что было десять шагов назад.
     */
    private void trimContext(List<Message> snapshot) {
        evictOldScreenshots(snapshot);
        if (textTokens(liveTail(snapshot)) > COMPRESS_AFTER_TOKENS) {
            compressOldToolResults(snapshot);
        }
    }

    /** Сколько последних снимков экрана остаются в контексте с картинкой. */
    static final int KEEP_SCREENSHOTS = 4;

    static void evictOldScreenshots(List<Message> snapshot) {
        int kept = 0;
        for (int i = snapshot.size() - 1; i >= 0; i--) {
            Message message = snapshot.get(i);
            if (message.attachmentsOrEmpty().isEmpty()) {
                continue;
            }
            if (++kept > KEEP_SCREENSHOTS) {
                snapshot.set(i, message.withoutAttachments());
            }
        }
    }

    /** Грубая цена одного снимка экрана в токенах (экран 1280×800). */
    static final long IMAGE_TOKENS = 1300;

    /** Грубая оценка токенов разговора без системного промпта и описаний инструментов. */
    static long estimatedTokens(List<Message> messages) {
        return textTokens(messages) + messages.stream().mapToLong(m -> m.attachmentsOrEmpty().size() * IMAGE_TOKENS).sum();
    }

    /** То же без картинок: по нему решается, пора ли сокращать старые результаты. */
    static long textTokens(List<Message> messages) {
        long chars = 0;
        for (Message message : messages) {
            if (message.content() != null) {
                chars += message.content().length();
            }
            for (ToolCall call : message.toolCallsOrEmpty()) {
                if (call.name() != null) chars += call.name().length();
                if (call.arguments() != null) chars += call.arguments().length();
            }
        }
        // смешанный русский/английский текст: около трёх символов на токен
        return chars / 3;
    }

    /**
     * «Живой» хвост момента: всё, что идёт после неизменного заголовка
     * (системный промпт, память, настроение, окружение). Именно его сохраняют
     * в дневник — заголовок туда попадать не должен, иначе в память уедет
     * 35-тысячный системный промпт и сломает пересказ.
     */
    private List<Message> liveTail(List<Message> snapshot) {
        int from = Math.min(lastHeaderSize, snapshot.size());
        return new ArrayList<>(snapshot.subList(from, snapshot.size()));
    }

    /** Строит контекст для текущего момента. */
    private List<Message> buildContext(boolean transportUp, int contextTokenLimit) {
        List<Message> snapshot = new ArrayList<>();
        // Системный промпт добавит LLM-клиент; история содержит только контекст.

        // Порядок блоков выбран по изменчивости: сверху то, что меняется редко,
        // снизу — то, что меняется каждый момент. Провайдер кэширует только
        // неизменный префикс, поэтому одна изменчивая строка в начале обесценила
        // бы кэш для всего, что идёт после неё. Здесь системный промпт, память,
        // дневник и чужие фразы стоят первыми и переиспользуются, а состояние,
        // доставка и время — в самом конце.

        // working memory — меняется после сброса разговора, а не каждый момент
        if (workingMemory != null) {
            String wm = workingMemory.read();
            if (!wm.isBlank()) snapshot.add(Message.user("<working_memory>\n" + wm + "\n</working_memory>"));
        }

        // личный дневник (недавние мысли)
        String journalText = journalContext.get();
        if (journalText != null && !journalText.isBlank()) {
            snapshot.add(Message.user("<your_personal_diary>\n"
                    + "These are pages from your personal diary — what you wrote for yourself, "
                    + "not for anyone else. This is your emotional truth about recent days:\n"
                    + journalText
                    + "</your_personal_diary>\n"));
        }

        // overheard phrases
        if (phraseCollector != null) {
            String overheard = phraseCollector.sample();
            if (!overheard.isBlank()) {
                String block = "<overheard_recently>\n"
                        + "Examples of language from different chats and comments, for general style context only. "
                        + "They are not this chat's history or shared memories; don't transfer their topics or copy phrases.\n"
                        + overheard + "</overheard_recently>\n";
                snapshot.add(Message.user(block));
            }
        }

        // ── дальше идут изменчивые блоки: они ломают кэш, поэтому стоят в конце ──

        // mood — меняется в течение дня
        if (mood != null) {
            String m = mood.asPromptSuffix();
            if (!m.isBlank()) snapshot.add(Message.user(m));
        }

        // emotional residue — меняется после разговоров
        if (residue != null) {
            String r = residue.asPromptSuffix();
            if (!r.isBlank()) snapshot.add(Message.user(r));
        }

        // surroundings — время суток и погода
        if (around != null) {
            String a = around.asPromptSuffix();
            if (!a.isBlank()) snapshot.add(Message.user(a));
        }

        String outfit = outfitContext.get();
        if (!outfit.isBlank()) snapshot.add(Message.user("<current_outfit>\n" + outfit + "\n</current_outfit>"));

        // delivery facts — меняются после каждой отправки, поэтому в самом конце
        String facts = deliveryFacts.get();
        if (!facts.isBlank()) snapshot.add(Message.user(facts));

        // время — меняется каждый момент
        java.time.ZonedDateTime now = java.time.ZonedDateTime.now();
        String localTime = now.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
                + " " + now.getZone().getId();
        snapshot.add(Message.user("Current local time: " + localTime));
        String recent = recentActivity.asPrompt(Math.max(0, contextTokenLimit / 2));
        if (!recent.isBlank()) snapshot.add(Message.user(recent));
        snapshot.add(Message.user("This is your own time. You can continue what you were doing, start something "
                + "in Telegram or the browser, switch between them, or choose to rest. Incoming notifications "
                + "are things you can take into account while deciding."
                + (transportUp ? "" : " Native Telegram is currently unavailable.")));

        // здесь заканчивается неизменный префикс (для кэша) и служебная строка
        // времени; дальше начинается «живая» часть момента — её и копим в память.
        lastHeaderSize = snapshot.size();
        return snapshot;
    }

    /** Adds incoming notifications at the next decision, without interrupting a tool. */
    private boolean appendNotifications(List<Message> snapshot, List<Notification> drainedNotifications, Toolbox tools,
                                        List<Notification> interrupted, boolean transportUp) {
        List<Notification> pending = new ArrayList<>();
        incoming.drainTo(pending);
        if (!interrupted.isEmpty() || !transportUp) {
            // После catch-up более свежее уведомление из того же чата заменяет старое.
            List<Notification> combined = new ArrayList<>(interrupted);
            combined.addAll(pending);
            pending.clear();
            interrupted.clear();
            var seenChats = new java.util.HashSet<String>();
            for (Notification notice : combined.reversed()) {
                String tag = chatNoticeTag(notice);
                if (tag != null && !seenChats.add(tag)) continue;
                (tag == null || transportUp ? pending : interrupted).add(notice);
            }
            java.util.Collections.reverse(pending);
            java.util.Collections.reverse(interrupted);
        }
        if (pending.isEmpty()) return false;

        drainedNotifications.addAll(pending);
        var bindings = attachNotificationTools(pending, tools);
        StringBuilder sb = new StringBuilder("<incoming_notifications>\n");
        sb.append("New notifications. Decide whether to keep doing what you were doing or look at one now.\n")
          .append("Use the exact tool names listed below. To open a chat, pass its chat_id to #open_chat_by_id.\n");
        for (int i = 0; i < pending.size(); i++) {
            Notification n = pending.get(i);
            if (n.text() != null && !n.text().isBlank()) sb.append("— ").append(n.text()).append('\n');
            if (!bindings.get(i).isEmpty()) {
                sb.append("  Tools for this notification: ")
                        .append(String.join(", ", bindings.get(i))).append('\n');
            }
        }
        snapshot.add(Message.user(sb.append("</incoming_notifications>\n").toString()));
        return true;
    }

    private static String chatNoticeTag(Notification notice) {
        String text = notice.text();
        if (notice.ownText() || text == null || !text.startsWith("<notification chat_id=\"")) return null;
        int end = text.indexOf('\n');
        return end < 0 ? null : text.substring(0, end);
    }

    /** Bind each notification's actions independently; bare names must never point at another chat. */
    static List<List<String>> attachNotificationTools(List<Notification> pending, Toolbox tools) {
        var reserved = new java.util.HashSet<>(tools.schemaNames());
        reserved.addAll(Toolbox.FINISHING);
        var counts = new java.util.HashMap<String, Integer>();
        for (var n : pending) {
            if (n.tools() != null) {
                for (Tool tool : n.tools().all()) counts.merge(tool.name(), 1, Integer::sum);
            }
        }
        var used = new java.util.HashSet<>(reserved);
        used.addAll(counts.keySet());
        List<List<String>> bindings = new ArrayList<>();
        for (Notification n : pending) {
            List<String> names = new ArrayList<>();
            bindings.add(names);
            if (n.tools() == null) continue;
            for (Tool tool : n.tools().all()) {
                String name = tool.name();
                if (reserved.contains(name) || counts.get(name) > 1) {
                    int index = bindings.size();
                    String base = name.substring(0, Math.min(name.length(), 48));
                    String alias = base + "_notice_" + index;
                    while (!used.add(alias)) alias = base + "_notice_" + ++index;
                    tool = tool.renamed(alias);
                }
                tools.add(tool);
                names.add("#" + tool.name());
            }
        }
        return bindings;
    }

    /** Добавить входящее уведомление в очередь (не блокирует, просто копится). */
    public void submit(Notification notification) {
        if (incoming.size() < 200) {
            incoming.add(notification);
        } else {
            log.warn("Очередь уведомлений переполнена — пропускаю: {}", notification.text());
        }
    }

    /** Принудительно разбудить для обработки (например, владелец написал). */
    public void wakeUp() {
        try {
            wakeHook.run();
        } catch (RuntimeException e) {
            log.debug("Не удалось разбудить: {}", e.getMessage());
        }
    }

    /** Доступен ли транспорт (для совместимости). */
    public boolean available() {
        return transportAvailable.getAsBoolean();
    }

    /** Текущая генерация транспорта. */
    public long generation() {
        return transportGeneration;
    }

    /** Принимает ли порывы (для Spontaneity — теперь всегда true). */
    public boolean acceptsImpulses() {
        return true;
    }

    /** Последний контекст как текст (для WebUi). */
    public String latestContextText() {
        return latestContext;
    }

    /** Высокоприоритетное уведомление (владелец) — кладём в начало очереди. */
    public void submitFirst(Notification notification) {
        incoming.addFirst(notification);
        while (incoming.size() > 200) {
            incoming.pollLast();
        }
    }

    /**
     * Остановка цикла. Не блокирует: только просит цикл завершиться и будит поток.
     * Дождаться завершения — через {@link #awaitStopped(java.time.Duration)}.
     * Так вызывающий сам решает, сколько ждать (в RaineApp это SHUTDOWN_GRACE).
     */
    public void stop() {
        stopping = true;
        if (lifeThread != null) {
            lifeThread.interrupt();
        }
    }

    /** Ожидание остановки с таймаутом. */
    public boolean awaitStopped(java.time.Duration timeout) {
        try {
            return stopped.await(timeout.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Текущий контекст (для WebUi и JournalWriter). */
    public List<Message> context() {
        synchronized (memoryAccumulator) {
            if (!memoryAccumulator.isEmpty()) {
                List<Message> combined = new ArrayList<>(memoryAccumulator);
                combined.addAll(currentContext);
                return List.copyOf(combined);
            }
        }
        return List.copyOf(currentContext);
    }

    public void clearContext() {
        synchronized (memoryAccumulator) {
            memoryAccumulator.clear();
        }
        currentContext = new ArrayList<>();
    }

    /**
     * Ждёт, пока цикл не выйдет из активного момента. Тот, кто читает контекст
     * снаружи (сохранение памяти при остановке), иначе гонялся бы с живым ходом.
     */
    public boolean awaitIdle(java.time.Duration limit) {
        long deadline = System.nanoTime() + limit.toNanos();
        while (System.nanoTime() < deadline) {
            String current = phase;
            if ("waiting".equals(current) || "stopped".equals(current)) {
                return true;
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return "waiting".equals(phase) || "stopped".equals(phase);
    }

    public void onContextOverflow(Runnable action) {
        this.onContextOverflow = action != null ? action : () -> {};
    }

    /** Количество непрочитанных уведомлений в очереди. */
    public int queued() {
        return incoming.size();
    }

    /** Непрочитанные уведомления как список (для WebUi). */
    public List<Notification> notifications() {
        return new ArrayList<>(incoming);
    }

    /** Удалить уведомления по тегу (для TelegramTools). */
    public void discardMatching(String tag) {
        if (tag == null || tag.isEmpty()) {
            return;
        }
        for (Notification notification : List.copyOf(incoming)) {
            if (!notification.ownText()
                    && notification.text() != null
                    && notification.text().contains(tag)) {
                incoming.remove(notification);
            }
        }
    }

    /** Установить текущий chat_id (для TelegramTools). */
    public void setCurrentChatId(long chatId) {
        // не используется в LifeLoop
    }

    /** Коллбэк на бездействие (для совместимости). */
    public void onIdle(Runnable cb) {
        // LifeLoop сам управляет паузами между моментами
    }

    public void transport(java.util.function.BooleanSupplier available,
                          java.util.function.LongSupplier generation,
                          java.util.function.LongConsumer bind,
                          java.util.function.Supplier<String> facts,
                          Runnable onReconnect) {
        this.transportAvailable = available;
        this.transportGen = generation;
        this.bindGen = bind;
        this.deliveryFacts = facts;
        this.onReconnect = onReconnect;
    }

    public void offlineLife(boolean enabled) {
        this.offlineLife = enabled;
    }

    public void onNotificationHandled(java.util.function.Consumer<Notification> cb) {
        this.onNotificationHandled = cb;
    }

    public void onMomentEnded(Runnable cb) {
        this.onMomentEnded = cb;
    }

    public void onNotificationFailed(java.util.function.BiConsumer<Notification, RuntimeException> cb) {
        this.onNotificationFailed = (n, e) -> cb.accept(n, e);
    }

    /** Недавние страницы личного дневника — подмешиваются в контекст момента. */
    public void journal(java.util.function.Supplier<String> journalContext) {
        this.journalContext = journalContext == null ? () -> "" : journalContext;
    }

    public void outfitContext(java.util.function.Supplier<String> context) {
        outfitContext = context;
    }

    /** Что уже созрело из её собственных отложенных возвратов. */
    public void reminders(java.util.function.Supplier<List<Notification>> reminders) {
        this.reminders = reminders == null ? List::of : reminders;
    }

    public void nextReminderMillis(java.util.function.LongSupplier delay) {
        this.nextReminderMillis = delay;
    }

    /** Отдых/сон перед очередным моментом (блокирует, пока она спит). */
    public void rest(Runnable restTick) {
        rest(restTick, null);
    }

    /** Отдых и отдельное пробуждение: сообщение владельца не должно начинать новый сон. */
    public void rest(Runnable restTick, Runnable wakeHook) {
        this.restTick = restTick == null ? () -> {} : restTick;
        this.wakeHook = wakeHook == null ? () -> {} : wakeHook;
    }

    public void shutdown() {
        stopping = true;
        if (lifeThread == null) {
            return;   // цикл так и не запустили — ждать нечего
        }
        lifeThread.interrupt();
        try { stopped.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
