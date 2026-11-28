package ru.rainedev.raine.llm;

/** Status-bearing endpoint error; response bodies never need to be parsed by callers. */
public final class LlmFailure extends IllegalStateException {
    private final int status;
    public LlmFailure(int status, String message) { super(message); this.status = status; }
    public int status() { return status; }
    public boolean retryable() {
        String text = getMessage() == null ? "" : getMessage().toLowerCase();
        // Слишком длинный запрос повтором не лечится — только сокращением.
        if (text.contains("context length") || text.contains("context_length")
                || text.contains("too many tokens") || text.contains("maximum context")
                || text.contains("prompt is too long") || text.contains("request too large")) {
            return false;
        }
        if (status == 408 || status == 429 || status >= 500) {
            return true;
        }
        // Шлюзы иногда сообщают о временно недоступной модели кодом 400 —
        // это не ошибка запроса, а перегрузка на их стороне. Повтор помогает.
        if (status == 400) {
            return text.contains("модель недоступна")
                    || text.contains("model is unavailable")
                    || text.contains("model unavailable")
                    || text.contains("overloaded")
                    || text.contains("try again later");
        }
        return false;
    }
    public boolean requiresOperator() { return status == 401 || status == 402 || status == 403; }
}
