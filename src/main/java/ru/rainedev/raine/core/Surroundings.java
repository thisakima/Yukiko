package ru.rainedev.raine.core;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.DayOfWeek;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Что вокруг: время суток и погода за окном.
 * <p>
 * Без этого она живёт вне мира — не знает, что сейчас ночь или что третий день
 * льёт дождь. А человеку такие вещи задают настроение и дают о чём заговорить.
 */
public final class Surroundings {

    private static final Logger log = LoggerFactory.getLogger(Surroundings.class);

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm");

    private static final String[] WEEKDAYS = {
            "", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday"
    };

    /** Текущее местоположение и активность по времени и дню недели. */
    public record LocationActivity(String location, String activity, boolean isCollege, boolean isHome, boolean isTransit, boolean isNight) {}

    /** Модельный распорядок, а не подтверждённое расписание занятий или геолокация. */
    public record RoutineBlock(int startMinute, int endMinute, String label, LocationActivity context) {}

    private static RoutineBlock block(int start, int end, String label, String place, String activity,
                                      boolean college, boolean home, boolean transit, boolean night) {
        return new RoutineBlock(start, end, label, new LocationActivity(place, activity, college, home, transit, night));
    }

    private static final java.util.List<RoutineBlock> WEEKDAY = java.util.List.of(
            block(0, 420, "Ночные часы", "дома", "ночное время", false, true, false, true),
            block(420, 540, "Утро и сборы", "дома", "собирается по делам", false, true, false, false),
            block(540, 930, "Рабочее окно", "на учёбе или работе", "учёба, работа или перерыв", true, false, false, false),
            block(930, 1080, "Дорога и дела", "в пути", "дорога домой или дела", false, false, true, false),
            block(1080, 1380, "Свободный вечер", "дома", "свободное время", false, true, false, false),
            block(1380, 1440, "Поздний вечер", "дома", "время перед сном", false, true, false, true));

    private static final java.util.List<RoutineBlock> WEEKEND = java.util.List.of(
            block(0, 480, "Ночные часы", "дома", "ночное время", false, true, false, true),
            block(480, 660, "Свободное утро", "дома", "нет обязательных дел по умолчанию", false, true, false, false),
            block(660, 1080, "Свободный день", "не задано", "время для прогулок, встреч или отдыха", false, false, false, false),
            block(1080, 1380, "Свободный вечер", "дома", "свободное время", false, true, false, false),
            block(1380, 1440, "Поздний вечер", "дома", "время перед сном", false, true, false, true));

    public static java.util.List<RoutineBlock> routine(DayOfWeek day) {
        return day == DayOfWeek.SATURDAY || day == DayOfWeek.SUNDAY ? WEEKEND : WEEKDAY;
    }

    public boolean enabled() { return enabled; }

    public record Scene(String location, String activity, Instant expiresAt) {}
    private volatile Scene reportedScene;

    public java.util.Optional<Scene> reportedAt(Instant now) {
        Scene scene = reportedScene;
        return enabled && scene != null && now.isBefore(scene.expiresAt())
                ? java.util.Optional.of(scene) : java.util.Optional.empty();
    }

    /** A temporary correction to the routine, not a permanent location or a claim of physical tracking. */
    public void reportScene(String location, String activity, Instant now, Duration duration) {
        reportedScene = new Scene(location, activity, now.plus(duration));
    }

    public LocationActivity currentLocationActivity() {
        return locationActivityAt(LocalDateTime.now());
    }

    public static LocationActivity locationActivityAt(LocalDateTime at) {
        int minute = at.getHour() * 60 + at.getMinute();
        return routine(at.getDayOfWeek()).stream().filter(b -> minute >= b.startMinute() && minute < b.endMinute())
                .findFirst().orElseThrow().context();
    }

    /** Погода меняется медленно — спрашивать чаще незачем. */
    private static final Duration WEATHER_FRESHNESS = Duration.ofMinutes(30);

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    private final boolean enabled;
    private final double latitude;
    private final double longitude;

    private String weather = "";
    private Instant weatherAsOf = Instant.EPOCH;

    public Surroundings(boolean enabled, double latitude, double longitude) {
        this.enabled = enabled;
        this.latitude = latitude;
        this.longitude = longitude;
    }

    /** Дополнение к системному промпту — короткое, оно читается каждый раз. */
    public String asPromptSuffix() {
        return suffix(true);
    }

    /**
     * То же состояние, но без погоды. Нужно там, где ждать сеть нельзя:
     * например, пока телефон звонит и решение «брать ли трубку» должно быть
     * принято сейчас, а не через пятнадцать секунд таймаута прогноза.
     */
    public String asPromptSuffixWithoutWeather() {
        return suffix(false);
    }

    private String suffix(boolean withWeather) {
        if (!enabled) {
            return "";
        }
        java.time.LocalDateTime nowDT = java.time.LocalDateTime.now();
        LocalTime now = nowDT.toLocalTime();
        java.time.DayOfWeek dow = nowDT.getDayOfWeek();
        boolean weekend = dow == java.time.DayOfWeek.SATURDAY || dow == java.time.DayOfWeek.SUNDAY;
        StringBuilder out = new StringBuilder("<around_you>\nNow: ")
                .append(WEEKDAYS[dow.getValue()]).append(", ")
                .append(partOfDay(now)).append(", ").append(TIME.format(now))
                .append(weekend ? ", a day off." : ", a weekday.");

        if (withWeather) {
            String outside = currentWeather();
            if (!outside.isEmpty()) {
                out.append(" Outside: ").append(outside).append('.');
            }
        }

        // где она и чем занята прямо сейчас: без этого она не понимает,
        // что сидит на паре или едет в автобусе, и отвечает так, будто
        // лежит дома на кровати
        var reported = reportedAt(Instant.now());
        if (reported.isPresent()) {
            Scene scene = reported.get();
            return out.append("\nRight now you are: ").append(scene.location())
                    .append(" — ").append(scene.activity()).append(".\n</around_you>\n").toString();
        }
        out.append("\nUsually at this time you're ").append(routineEnglish(locationActivityAt(nowDT))).append('.');
        out.append(" If your notes say otherwise, trust them: the time alone doesn't say ");
        out.append("where you are or how you feel.");

        return out.append("\n</around_you>\n").toString();
    }

    /** То же место и занятие словами для подсказки; таблица распорядка остаётся русской — её читает веб-панель. */
    static String routineEnglish(LocationActivity where) {
        if (where.isCollege()) return "busy with studies or work, in classes or on a break";
        if (where.isTransit()) return "on the way, heading home or running errands";
        if (where.isNight()) return "at home, late";
        if (where.isHome()) return "at home with free time";
        return "wherever you feel like: a walk, friends, or rest";
    }

    /**
     * Как она себя чувствует в зависимости от времени суток И места.
     */
    private static String timeState(LocalTime now, LocationActivity locAct) {
        int hour = now.getHour();

        if (locAct.isCollege) {
            if (hour >= 8 && hour < 15) {
                return "Занята учёбой или работой. Отвечает с задержкой, коротко, может с опечатками — пишет с телефона на бегу. ";
            }
            if (hour >= 15 && hour < 16) {
                return "Перерыв. Может ответить быстрее, но всё равно коротко. ";
            }
            if (hour >= 16 && hour < 17) {
                return "Закончила дела, собирается домой. Пишет на ходу, может с опечатками. ";
            }
        }

        if (locAct.isHome) {
            if (hour >= 22 || hour < 7) {
                return "Дома, поздно. Усталая, пишет лениво, много опечаток, голосовые вместо текста. ";
            }
            if (hour >= 17 && hour < 22) {
                return "Дома, вечер. Отвечает быстро, может писать длинно, голосовые, мемы. ";
            }
            if (hour >= 11 && hour < 17) {
                return "Дома, день. Отвечает нормально, может писать длинно. ";
            }
        }

        if (locAct.isTransit) {
            return "В транспорте. Пишет с телефона, коротко, с опечатками. ";
        }

        if (locAct.isNight) {
            return "Полночь. Полусонная, коротко, опечатки, мысли путаются. ";
        }

        return "";
    }

    /**
     * Как она себя чувствует в зависимости от времени суток. Это делает
     * ответы ритмичными: утром сонная, днём живая, вечером уставшая,
     * ночью полусонная. Не просто декорация — реально влияет на то,
     * как и что она пишет.
     */
    private static String timeState(LocalTime now) {
        int hour = now.getHour();
        if (hour >= 2 && hour < 6) {
            return "Я должна спать. Если отвечаю — то полусонно, коротко, "
                    + "с задержками. Мысли путаются.";
        }
        if (hour >= 6 && hour < 9) {
            return "Только проснулась или просыпаюсь. Сонная, медленная, "
                    + "нужен кофе чтобы включиться.";
        }
        if (hour >= 11 && hour < 14) {
            return "Начинаю хотеть есть, если не обедала.";
        }
        if (hour >= 14 && hour < 16) {
            return "Сытая после обеда (или голодная, если пропустила). "
                    + "Немного вялая после еды.";
        }
        if (hour >= 17 && hour < 20) {
            return "Уже хочется домой или уже дома, отдыхаю.";
        }
        if (hour >= 20 && hour < 23) {
            return "Вечер, устала за день. Хочется залипнуть в телефон, "
                    + "ничего не делать.";
        }
        if (hour >= 23 || hour < 2) {
            return "Поздно, глаза слипаются, но не хочется ложиться. "
                    + "Ленивые ответы, опечатки, короткие сообщения.";
        }
        return "";
    }

    static String partOfDay(LocalTime time) {
        int hour = time.getHour();
        if (hour < 5) {
            return "late night";
        }
        if (hour < 11) {
            return "morning";
        }
        if (hour < 17) {
            return "afternoon";
        }
        if (hour < 23) {
            return "evening";
        }
        return "night";
    }

    private String currentWeather() {
        if (Duration.between(weatherAsOf, Instant.now()).compareTo(WEATHER_FRESHNESS) < 0) {
            return weather;
        }
        try {
            String url = ("https://api.open-meteo.com/v1/forecast?latitude=%s&longitude=%s"
                    + "&current=temperature_2m,weather_code").formatted(latitude, longitude);
            HttpResponse<String> response = http.send(
                    HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 != 2) {
                return weather;
            }
            JsonNode current = mapper.readTree(response.body()).path("current");
            int temperature = (int) Math.round(current.path("temperature_2m").asDouble());
            weather = "%s, %+d".formatted(describe(current.path("weather_code").asInt(-1)), temperature);
            weatherAsOf = Instant.now();
            log.debug("Погода обновлена: {}", weather);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            // без погоды разговор беднее, но продолжается; попробуем в следующий раз
            log.debug("Погода недоступна: {}", e.getMessage());
        }
        return weather;
    }

    /** Коды погоды по стандарту, которым отвечает служба прогноза. */
    static String describe(int code) {
        return switch (code) {
            case 0 -> "clear";
            case 1, 2 -> "partly cloudy";
            case 3 -> "overcast";
            case 45, 48 -> "fog";
            case 51, 53, 55, 56, 57 -> "drizzle";
            case 61, 63, 80, 81 -> "rain";
            case 65, 82 -> "heavy rain";
            case 66, 67 -> "freezing rain";
            case 71, 73, 75, 77, 85, 86 -> "snow";
            case 95, 96, 99 -> "a thunderstorm";
            default -> "unclear weather";
        };
    }
}
