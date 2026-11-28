package ru.rainedev.raine.browser;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.playwright.Page;
import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * То, что она «видит» на экране, — словами: адрес, заголовок, кликабельные
 * элементы с номерами и координатами, всплывающие сообщения и текст, который
 * сейчас в поле зрения.
 * <p>
 * Координаты — в шкале модели: 0..1000 по ширине и по высоте экрана (левый
 * и верхний края 0, правый и нижний 1000). Модель читает с картинки именно
 * такие; в пиксели их переводит {@link BrowserTools}, потому что просьба
 * «назови пиксели» заставляет модель пересчитывать и промахиваться.
 * <p>
 * Это чтение экрана, а не всей страницы: текст берётся только из того, что
 * попадает в окно, — как человек, который видит лист, а не всю книгу разом.
 * Картинку к этому прикладывает {@link BrowserTools}: снимок экрана идёт
 * модели изображением, а разметка даёт точный текст и точные координаты.
 * <p>
 * Номера ({@code data-raine-ref}) проставляются прямо в DOM, поэтому следующим
 * действием она может сказать «кликни 7» — и {@link BrowserTools} найдёт
 * элемент по {@code [data-raine-ref="7"]}. Координаты же берутся прямо с
 * экрана и работают всегда, даже там, где до элемента через DOM не дотянуться.
 */
public record BrowserSnapshot(String url, String title, List<Mark> marks, List<String> notices, String text,
                               int width, int height) {

    private static final Logger log = LoggerFactory.getLogger(BrowserSnapshot.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Столько элементов помечается за раз: больше — контекст захлебнётся. */
    private static final int MAX_MARKS = 50;
    private static final java.util.concurrent.atomic.AtomicInteger NEXT_REF = new java.util.concurrent.atomic.AtomicInteger(1);

    /** Сколько текста с экрана показывать. */
    private static final int TEXT_LIMIT = 3000;

    /** Длинная подпись элемента обрезается. */
    private static final int LABEL_LIMIT = 80;

    /**
     * Один помеченный элемент. x и y — центр видимой части в шкале 0..1000
     * по ширине и высоте экрана: туда человек и целился бы, кликнув мышью.
     */
    public record Mark(int ref, String tag, String role, String label, int x, int y, String state, String group) {}

    /**
     * Обход интерактивных узлов. Возвращает JSON, а не объекты, — так надёжнее
     * переносится через границу {@code evaluate}. Сначала идут кнопки диалогов,
     * затем другие элементы в порядке сверху вниз.
     */
    private static final String CONTROL_LABEL = """
            el => String(el.getAttribute('aria-label') || (el.getAttribute('aria-labelledby') || '').split(/\\s+/)
              .map(id => document.getElementById(id)?.textContent || '').join(' ').trim() || el.getAttribute('placeholder')
              || el.getAttribute('title') || el.labels?.[0]?.innerText
              || (el.matches('input[type="submit"], input[type="button"]') ? el.value : '')
              || el.innerText || el.textContent || '').replace(/\\s+/g, ' ').trim()
            """;
    private static final String CONTROL_KEY = """
            (el, label) => [el.tagName.toLowerCase(), el.getAttribute('role') || '', label,
              el.getAttribute('href'), el.getAttribute('type')].join('\\u0000')
            """;

    /** Виден ли элемент и попадает ли его прямоугольник в окно. */
    private static final String VISIBILITY = """
            const vh = window.innerHeight, vw = window.innerWidth;
              const shown = (el) => {
                if (el.closest('[inert]')) return false;
                if (el.checkVisibility) return el.checkVisibility({checkOpacity: true, checkVisibilityCSS: true});
                const st = getComputedStyle(el);
                return st.visibility === 'visible' && st.opacity !== '0';
              };
              const inView = (r) => r.width > 1 && r.height > 1 && r.bottom > 0 && r.top < vh && r.right > 0 && r.left < vw;
            """;

    /**
     * Текст, который сейчас на экране. Идёт по текстовым узлам документа,
     * берёт только видимые и попавшие в окно, а соседние узлы одной строки
     * склеивает — так «<b>при</b>вет» остаётся словом, а абзацы — абзацами.
     */
    private static final String SCREEN_TEXT = """
            (limit) => {
              const skip = /^(SCRIPT|STYLE|NOSCRIPT|TEMPLATE|TEXTAREA)$/;
              const lines = [];
              let line = null, size = 0;
              const walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT);
              for (let node = walker.nextNode(); node; node = walker.nextNode()) {
                if (size > limit * 2) break;
                const raw = node.nodeValue;
                if (!raw || !raw.trim()) continue;
                const el = node.parentElement;
                if (!el || skip.test(el.tagName) || !shown(el)) continue;
                const range = document.createRange();
                range.selectNodeContents(node);
                let rect = null;
                for (const r of range.getClientRects()) { if (inView(r)) { rect = r; break; } }
                if (!rect) continue;
                const value = raw.replace(/\\s+/g, ' ');
                const top = Math.round(rect.top);
                const height = Math.max(1, Math.round(rect.height));
                if (line && Math.abs(line.top - top) <= Math.max(2, Math.min(line.height, height) * 0.6)) {
                  line.text += (rect.left > line.right + 1 && !line.text.endsWith(' ') ? ' ' : '') + value;
                  line.right = Math.max(line.right, rect.right);
                } else {
                  if (line) { lines.push(line.text.trim()); size += line.text.length; }
                  line = {text: value, top: top, height: height, right: rect.right};
                }
              }
              if (line) lines.push(line.text.trim());
              return lines.filter(Boolean).join('\\n').slice(0, limit);
            }
            """;

    private static final String MARKS_SCRIPT = """
            ([startRef, limit]) => {
              %s
              const labelOf = %s;
              const keyOf = %s;
              const screenText = %s;
              const sel = 'a[href], button, input, textarea, select, [role="button"], [role="link"], \
            [role="textbox"], [role="menuitem"], [role="tab"], [role="checkbox"], [role="radio"], \
            [role="combobox"], [role="slider"], [role="switch"], [onclick], [tabindex]:not([tabindex="-1"])';
              const nodes = Array.from(document.querySelectorAll(sel));
              // старые метки могли остаться с прошлого снимка: без сброса
              // новый ref мог бы указывать сразу на два элемента
              try { document.querySelectorAll('[data-raine-ref]').forEach(el => el.removeAttribute('data-raine-ref')); } catch (e) {}
              const dialog = 'dialog[open], [role="dialog"], [role="alertdialog"], [aria-modal="true"]';
              const notices = [];
              for (const el of document.querySelectorAll(dialog + ', [role="alert"], [role="status"]')) {
                if (notices.length >= 6) break;
                if (!shown(el) || !inView(el.getBoundingClientRect())) continue;
                const text = (el.innerText || el.getAttribute('aria-label') || '').replace(/\\s+/g, ' ').trim();
                const excerpt = text.length > 320 ? text.slice(0, 320) + '\\u2026' : text;
                if (excerpt && !notices.includes(excerpt)) notices.push(excerpt);
              }
              const refs = window.__raineBrowserRefs ||= new WeakMap();
              const groupOf = el => {
                const form = el.closest('form');
                if (form) {
                  const label = form.querySelector('legend')?.innerText || form.getAttribute('aria-label') || form.getAttribute('name') || '';
                  return label ? 'form: ' + label.replace(/\\s+/g, ' ').trim() : 'form';
                }
                const section = el.closest('section,fieldset,[role="group"],[role="radiogroup"]');
                if (!section) return '';
                const label = section.querySelector('legend,[aria-label],h1,h2,h3,h4')?.innerText
                  || section.getAttribute('aria-label') || '';
                return label ? 'group: ' + label.replace(/\\s+/g, ' ').trim() : '';
              };
              const cands = [];
              for (const el of nodes) {
                const r = el.getBoundingClientRect();
                if (!inView(r) || !shown(el)) continue;
                cands.push([el, r, el.closest(dialog) ? 0 : 1]);
              }
              cands.sort((a, b) => (a[2] - b[2]) || (a[1].top - b[1].top) || (a[1].left - b[1].left));
              const out = [];
              const stateOf = el => {
                const state = [];
                const role = el.getAttribute('role') || '';
                if (el.matches('input[type="range"]')) {
                  state.push('value=' + el.value + ' min=' + (el.min || '0') + ' max=' + (el.max || '100'));
                } else if (role === 'slider') {
                  for (const attr of ['aria-valuenow', 'aria-valuemin', 'aria-valuemax', 'aria-valuetext']) {
                    if (el.hasAttribute(attr)) state.push(attr.slice(5) + '=' + el.getAttribute(attr));
                  }
                }
                 if (el.matches('input[type="checkbox"], input[type="radio"]')) state.push(el.checked ? 'checked' : 'unchecked');
                if (el.matches('select')) {
                  const chosen = Array.from(el.selectedOptions).map(option => option.label).filter(Boolean).join(', ');
                  if (chosen) state.push('selected=' + chosen.slice(0, 120));
                }
                if (el === document.activeElement) state.push('focused');
                if (el.matches(':disabled, [aria-disabled="true"]')) state.push('disabled');
                if (el.matches('input[required], textarea[required], select[required], [aria-required="true"]')) state.push('required');
                if (el.matches('[aria-invalid="true"]')) state.push('invalid');
                for (const attr of ['aria-checked', 'aria-selected', 'aria-pressed', 'aria-expanded']) {
                  if (el.hasAttribute(attr)) state.push(attr.slice(5) + '=' + el.getAttribute(attr));
                }
                return state.join(' ');
              };
              let nextRef = startRef;
              for (const c of cands) {
                if (out.length >= %d) break;
                const el = c[0], r = c[1];
                const tag = el.tagName ? el.tagName.toLowerCase() : '';
                const role = el.getAttribute('role') || '';
                let label = labelOf(el);
                const key = keyOf(el, label);
                const old = refs.get(el);
                const ref = old?.key === key ? old.ref : nextRef++;
                refs.set(el, {key: key, ref: ref});
                el.setAttribute('data-raine-ref', String(ref));
                if (label.length > %d) label = label.slice(0, %d) + '\\u2026';
                out.push({ref: ref, tag: tag, role: role, label: label,
                  x: Math.round((Math.max(0, r.left) + Math.min(vw, r.right)) / 2 / vw * 1000),
                  y: Math.round((Math.max(0, r.top) + Math.min(vh, r.bottom)) / 2 / vh * 1000),
                  state: stateOf(el), group: groupOf(el)});
              }
              return JSON.stringify({url: location.href, title: document.title, marks: out, notices: notices,
                width: vw, height: vh, text: screenText(limit)});
            }
            """.formatted(VISIBILITY, CONTROL_LABEL, CONTROL_KEY, SCREEN_TEXT, MAX_MARKS, LABEL_LIMIT, LABEL_LIMIT);

    /** Снимает состояние экрана. Вызывать на потоке браузера. */
    public static BrowserSnapshot capture(Page page) {
        try {
            Object result = page.evaluate(MARKS_SCRIPT, List.of(NEXT_REF.getAndAdd(MAX_MARKS), TEXT_LIMIT));
            JsonNode data = MAPPER.readTree(result.toString());
            List<Mark> marks = new ArrayList<>();
            for (JsonNode node : data.path("marks")) {
                marks.add(new Mark(
                        node.path("ref").asInt(),
                        node.path("tag").asText(""),
                        node.path("role").asText(""),
                        node.path("label").asText(""),
                        node.path("x").asInt(),
                        node.path("y").asInt(),
                        node.path("state").asText(""),
                        node.path("group").asText("")));
            }
            List<String> notices = new ArrayList<>();
            for (JsonNode node : data.path("notices")) {
                notices.add(node.asText());
            }
            return new BrowserSnapshot(data.path("url").asText(), data.path("title").asText(), marks, notices,
                    data.path("text").asText(""), data.path("width").asInt(0), data.path("height").asInt(0));
        } catch (RuntimeException | java.io.IOException e) {
            log.debug("Не удалось разобрать экран: {}", e.getMessage());
            var viewport = page.viewportSize();
            return new BrowserSnapshot(page.url(), "", List.of(), List.of(), null,
                    viewport == null ? 0 : viewport.width, viewport == null ? 0 : viewport.height);
        }
    }

    /** Компактный текст для модели: адрес, заголовок, метки, текст на экране. Координаты в шкале 0..1000. */
    public String render() {
        return render(false);
    }

    /**
     * @param pixels true — координаты элементов пересчитать в пиксели экрана
     *               (для моделей, которые в них попадают лучше)
     */
    public String render(boolean pixels) {
        StringBuilder out = new StringBuilder();
        out.append("<browser url=\"").append(escape(url))
                .append("\" title=\"").append(escape(title)).append('"');
        if (width > 0 && height > 0) {
            out.append(" screen=\"").append(width).append('x').append(height).append('"');
        }
        out.append(" coordinates=\"").append(pixels ? "pixels" : "0..1000").append("\">\n");
        if (!notices.isEmpty()) {
            out.append("Page messages and dialogs on screen:\n");
            for (String notice : notices) {
                out.append("- ").append(escape(notice)).append('\n');
            }
        }
        if (marks.isEmpty()) {
            out.append("Controls on screen: none found");
            out.append(text == null ? " — the screen could not be read.\n" : ".\n");
        } else {
            out.append("Controls on screen ([ref] at x,y ").append(pixels ? "in pixels of the screen" : "on the 0..1000 scale")
                    .append(" — click it by ref or at those coordinates):\n");
            for (Mark mark : marks) {
                out.append('[').append(mark.ref()).append("] at ").append(pixels ? pixelX(mark.x()) : mark.x())
                        .append(',').append(pixels ? pixelY(mark.y()) : mark.y()).append(' ');
                String kind = mark.role().isBlank() ? mark.tag() : mark.role();
                out.append(kind.isEmpty() ? "element" : kind);
                if (!mark.label().isBlank()) {
                    out.append(" \"").append(escape(mark.label())).append('"');
                }
                if (!mark.state().isBlank()) out.append(" (").append(escape(mark.state())).append(')');
                if (!mark.group().isBlank()) out.append(" — ").append(escape(mark.group()));
                out.append('\n');
            }
        }
        out.append("</browser>\n");
        if (text == null) {
            out.append("<on_screen>\nThe text on screen could not be read.\n</on_screen>\n");
        } else if (!text.isBlank()) {
            out.append("<on_screen>\n").append(escape(text.strip())).append("\n</on_screen>\n");
        }
        return out.toString();
    }

    private int pixelX(int scaled) {
        return (int) Math.round(scaled / 1000.0 * Math.max(0, width - 1));
    }

    private int pixelY(int scaled) {
        return (int) Math.round(scaled / 1000.0 * Math.max(0, height - 1));
    }

    /** Элемент по номеру — для клика и ввода. */
    public static String refSelector(int ref) {
        return "[data-raine-ref=\"" + ref + "\"]";
    }

    private static final String VALIDATE_REF = """
            (ref) => {
              const el = document.querySelector(`[data-raine-ref="${ref}"]`);
              const old = el && window.__raineBrowserRefs?.get(el);
              if (old?.ref !== ref) return false;
              %s
              if (!shown(el) || !inView(el.getBoundingClientRect()) || el.matches(':disabled, [aria-disabled="true"]')) return false;
              const labelOf = %s;
              const keyOf = %s;
              return old.key === keyOf(el, labelOf(el));
            }
            """.formatted(VISIBILITY, CONTROL_LABEL, CONTROL_KEY);

    static boolean matchesLatestRef(Page page, int ref) {
        return Boolean.TRUE.equals(page.evaluate(VALIDATE_REF, ref));
    }

    private static String escape(String value) {
        return value == null ? "" : value.replace("&", "&amp;").replace("\"", "&quot;")
                .replace("<", "&lt;").replace(">", "&gt;");
    }
}
