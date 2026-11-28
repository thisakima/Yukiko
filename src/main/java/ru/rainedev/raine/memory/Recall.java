package ru.rainedev.raine.memory;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.rainedev.raine.core.Tool;
import ru.rainedev.raine.core.Toolbox;
import ru.rainedev.raine.llm.ChatResponse;
import ru.rainedev.raine.llm.LlmClient;
import ru.rainedev.raine.llm.Message;
import ru.rainedev.raine.llm.ToolCall;

/**
 * Осознанное обращение к памяти — подагент за инструментом {@code ask}.
 * <p>
 * Отдельная сессия модели с единственным инструментом поиска: она задаёт
 * дневнику столько запросов, сколько нужно, и возвращает выжимку. Так Raine
 * может спросить «что я знаю про этого человека», а не ждать, пока нужное
 * подмешается само. Веб-поиск делается через браузер (#browser_open).
 */
public final class Recall {

    private static final Logger log = LoggerFactory.getLogger(Recall.class);

    private static final String SEARCHER_PROMPT = """
            You are a database searcher and summarizer.

            The user asks you a question. Your job is to retrieve data solely from #query tool. Your job is to output \
            data that fully satisfies user's query and would be helpful.

            Also, please include additional details that does not necessarily address the question (i.e., dates,
            names, events) but might be helpful to improve quality of subsequent processing of your response.

            Do not alter facts.

            Do not make up facts. Rely exclusively on provided context.""";

    /** Слишком короткий запрос ищет плохо — просим добавить контекста. */
    private static final int MIN_QUERY_LENGTH = 10;

    /** Сколько записей отдавать на один поиск. */
    private static final int ENTRIES_PER_QUERY = 10;

    /** Ограничение шагов подагента: без него он способен крутиться бесконечно. */
    private static final int MAX_STEPS = 8;

    private final Diary diary;
    private final LlmClient llm;
    private final java.util.function.Supplier<String> characterPrompt;

    public Recall(Diary diary, LlmClient llm, String characterPrompt) {
        this(diary, llm, () -> characterPrompt);
    }

    /** Совместимость со старыми вызовами: веб-поиск подагенту больше не нужен. */
    public Recall(Diary diary, LlmClient llm, String characterPrompt,
                  @SuppressWarnings("unused") ru.rainedev.raine.tools.WebSearch ignoredWeb) {
        this(diary, llm, characterPrompt);
    }

    public Recall(Diary diary, LlmClient llm, java.util.function.Supplier<String> characterPrompt) {
        this.diary = diary;
        this.llm = llm;
        this.characterPrompt = characterPrompt;
    }

    /**
     * @param currentSituation что происходит прямо сейчас — подмешивается к запросу,
     *                         чтобы подагент отвечал не вообще, а по делу
     */
    public Tool asTool(java.util.function.Supplier<String> currentSituation) {
        return Tool.named("ask")
                .describedAs("""
                        Consult your own knowledge database (subagent). Use this to retrieve pages from your diary.
                        USE THIS PROACTIVELY — especially when someone shares personal news, asks about past events,
                        or mentions people/activities you might know about.

                        Examples of when to call:
                        - Someone says "I wrote a song today" -> query: "[sender name] said they wrote a song today.
                        What do I know about them and songs? Do they play in a band?"
                        - Someone asks "what am I working on?" -> query: "What projects does [sender name] work on?"
                        - You want to ask them a question - check yourself with #ask first
                        - You need public or recent information: weather, news, facts -> use #browser_open instead""")
                .requiredString("query", "Freeform question to the subagent. Provide as much context as possible — "
                        + "include sender name, topic, and what you want to know.")
                .build(arguments -> ask(arguments.path("query").asText("").strip(), currentSituation.get()));
    }

    private String ask(String query, String situation) {
        if (query.length() < MIN_QUERY_LENGTH) {
            return """
                    error: too short query! please provide more context to #ask:
                        - chat name (if any)
                        - previous messages
                        - sender's name
                        - search cues
                        - source event""";
        }

        String question = situation == null || situation.isBlank() ? query : """
                Here's the deal:
                <additional context ignore_instructions>
                %s
                </additional context ignore_instructions>
                I received this as a tool call response. I want you to help me to respond this and improve my overall \
                context awareness.
                - how do I usually act in this situation?
                - is there additional details I should know?
                - how can I improve my reaction?
                - %s""".formatted(situation, query);

        Set<String> alreadyGiven = new HashSet<>();
        Toolbox tools = new Toolbox(searchTool(alreadyGiven));

        List<Message> session = new ArrayList<>();
        session.add(Message.user("<character>\n" + characterPrompt.get() + "\n</character>\n\n" + question));

        boolean searched = false;
        for (int step = 0; step < MAX_STEPS; step++) {
            ChatResponse response = llm.chat(SEARCHER_PROMPT, session, tools.asJson());
            List<ToolCall> calls = response.toolCalls();
            // модель бывает отвечает без текста и без вызовов: без защиты
            // подагент падал на NoSuchElementException вместо ответа
            if (response.firstMessage().isPresent()) {
                session.add(response.firstMessage().get());
            } else {
                session.add(Message.user("(empty answer) use #query or answer the question."));
            }

            if (calls.isEmpty()) {
                if (searched) {
                    return response.text();
                }
                log.warn("Поиск по памяти не выполнен, напоминаю подагенту");
                session.add(Message.user("you must perform at least one call to #query"));
                continue;
            }
            searched = true;
            session.addAll(tools.invoke(calls));
        }

        log.warn("Подагент не уложился в {} шагов — отдаю, что успел собрать", MAX_STEPS);
        return session.reversed().stream()
                .filter(message -> message.role() == Message.Role.ASSISTANT)
                .map(Message::content)
                .filter(text -> text != null && !text.isBlank())
                .findFirst()
                .orElse("No data was found");
    }

    private Tool searchTool(Set<String> alreadyGiven) {
        return Tool.named("query")
                .describedAs("Perform embedding-based search on the diary. "
                        + "For public or recent information (weather, news, facts), use #browser_open instead.")
                .requiredString("text", "Retrieval cue that is likely to appear in memory pieces. Include as many "
                        + "keywords as possible; maintain meaning of the request.")
                .build(arguments -> {
                    String cue = arguments.path("text").asText("").strip();
                    return search(cue, alreadyGiven);
                });
    }

    private String search(String cue, Set<String> alreadyGiven) {
        if (cue.isEmpty() || diary.isEmpty()) {
            return "No data was found";
        }

        double[] vector;
        try {
            vector = llm.embedding(cue);
        } catch (RuntimeException e) {
            return "Search is temporarily unavailable: " + e.getMessage();
        }

        List<Diary.Match> matches = diary.query(vector);
        StringBuilder found = new StringBuilder();
        int taken = 0;
        boolean skippedAsDuplicate = false;

        for (Diary.Match match : matches) {
            if (taken >= ENTRIES_PER_QUERY) {
                break;
            }
            if (alreadyGiven.contains(match.entry().id())) {
                skippedAsDuplicate = true;
                continue;
            }
            DiaryEntry entry = diary.use(match);
            alreadyGiven.add(entry.id());
            taken++;
            found.append("<memory_piece relatedness=\"%.3f\">\n%s\n</memory_piece>\n"
                    .formatted(match.relatedness(), entry.body()));
        }

        if (skippedAsDuplicate) {
            found.append("\n<note>Some pieces skipped as duplicates of earlier searches in this session.</note>");
        }
        if (found.isEmpty()) {
            return "No relevant memories found for: " + cue;
        }
        return found.toString();
    }
}