package ru.rainedev.raine.core;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.List;
import ru.rainedev.raine.llm.Message;

/** Bounded, in-process activity context, separate from the diary transcript. */
final class RecentActivity {
    private static final int MAX_ENTRIES = 16;
    private static final int MAX_ENTRY_CHARS = 800;
    private static final int MAX_PROMPT_CHARS = 4800;
    private final ArrayDeque<String> entries = new ArrayDeque<>();

    void add(List<Message> history) {
        var calls = new HashMap<String, String>();
        for (Message message : history) {
            if (message.role() == Message.Role.ASSISTANT) {
                calls.clear();
                for (var call : message.toolCallsOrEmpty()) {
                    if (call.name() != null && !Toolbox.FINISHING.contains(call.name())) {
                        calls.put(call.id(), call.name());
                    }
                }
                if (!calls.isEmpty() && message.content() != null && !message.content().isBlank()) {
                    remember("Previous thought: " + message.content());
                }
            } else if (message.role() == Message.Role.TOOL) {
                String name = calls.get(message.toolCallId());
                if (name != null && message.content() != null && !message.content().isBlank()) {
                    remember(name + ": " + message.content());
                }
            }
        }
    }

    private void remember(String entry) {
        entry = entry.strip().replaceAll("\\s+", " ");
        if (entries.size() == MAX_ENTRIES) entries.removeFirst();
        entries.addLast(entry.length() <= MAX_ENTRY_CHARS ? entry : entry.substring(0, MAX_ENTRY_CHARS - 1) + "…");
    }

    String asPrompt(int tokenBudget) {
        if (entries.isEmpty() || tokenBudget <= 0) return "";
        int remaining = Math.min(tokenBudget, MAX_PROMPT_CHARS / 3) * 3;
        var selected = new ArrayDeque<String>();
        for (var it = entries.descendingIterator(); it.hasNext() && remaining > 2; ) {
            String entry = it.next();
            if (entry.length() + 2 > remaining) {
                if (!selected.isEmpty()) break;
                entry = entry.substring(0, remaining - 3) + "…";
            }
            selected.addFirst(entry);
            remaining -= entry.length() + 2;
        }
        return "Recent activity from earlier moments. You may continue it or move on. "
                + "Get fresh page controls and chat refs before reusing them.\n- "
                + String.join("\n- ", selected);
    }
}
