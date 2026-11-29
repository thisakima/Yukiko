#!/usr/bin/env python3
"""
Camoufox-мост: антидетект Firefox для тела браузера Raine.
Java подключается по TCP-сокету и шлёт JSON-команды — мост выполняет их
через Camoufox (playwright API) и возвращает результат. По протоколу —
простые однострочные JSON, как в call_bridge.
"""
import sys, os, json, socket, threading, base64, traceback

try:
    from camoufox.sync_api import Camoufox
except ImportError as e:
    print(f"[ffbridge] camoufox не установлен: {e}", flush=True)
    sys.exit(1)

BRIDGE_PORT = int(os.environ.get("FF_BRIDGE_PORT", "19879"))
PROFILE_DIR = os.environ.get("FF_BRIDGE_PROFILE", os.path.expanduser("~/.camoufox_profile"))

state_lock = threading.Lock()
pw = None            # playwright instance
context = None       # persistent context
current_page = None

def page():
    global current_page
    with state_lock:
        if current_page is None or current_page.is_closed():
            current_page = context.new_page()
        return current_page

def b64(data):
    return base64.b64encode(data).decode()

# ────────────────────────── команды ──────────────────────────

def cmd_navigate(req):
    url = req["url"]
    if not url.startswith("http"):
        url = "https://" + url
    p = page()
    p.goto(url, wait_until="domcontentloaded", timeout=30000)
    return {"ok": True, "url": p.url, "title": p.title()}

def cmd_screenshot(req):
    p = page()
    opts = {}
    if "x" in req:
        opts["clip"] = {"x": req["x"], "y": req["y"], "width": req["width"], "height": req["height"]}
    img = p.screenshot(**opts)
    return {"ok": True, "png": b64(img)}

def cmd_click(req):
    p = page()
    viewport = p.viewport_size
    x = req["x"] / 1000 * viewport["width"] if req.get("scale") == "0..1000" else req["x"]
    y = req["y"] / 1000 * viewport["height"] if req.get("scale") == "0..1000" else req["y"]
    p.mouse.click(x, y)
    return {"ok": True}

def cmd_type(req):
    page().keyboard.type(req["text"], delay=35)
    return {"ok": True}

def cmd_key(req):
    page().keyboard.press(req["key"])
    return {"ok": True}

def cmd_scroll(req):
    dx, dy = req.get("dx", 0), req.get("dy", 0)
    x, y = req.get("x", 640), req.get("y", 400)
    page().mouse.move(x, y)
    page().mouse.wheel(dx, dy)
    return {"ok": True}

def cmd_drag(req):
    p = page()
    pts = req["points"]
    p.mouse.move(pts[0]["x"], pts[0]["y"])
    p.mouse.down()
    for pt in pts[1:]:
        steps = max(3, int(abs(pt["x"] - pts[0]["x"]) / 6) or 5)
        prev = pts[pts.index(pt)-1]
        for i in range(1, steps+1):
            t = i / steps
            px = prev["x"] + (pt["x"] - prev["x"]) * t
            py = prev["y"] + (pt["y"] - prev["y"]) * t
            p.mouse.move(px, py)
        import time as _t
        _t.sleep(0.15)
    p.mouse.up()
    return {"ok": True}

def cmd_fill(req):
    # надёжный ввод в contenteditable/inputs: playwright fill заменяет содержимое
    selector = req["selector"]
    text = req["text"]
    p = page()
    el = p.locator(selector).first
    el.click()
    import time as _t
    _t.sleep(0.2)
    el.fill(text)
    return {"ok": True}

def cmd_eval(req):
    r = page().evaluate(req["js"])
    return {"ok": True, "value": json.dumps(r, ensure_ascii=False, default=str)}

def cmd_html(req):
    return {"ok": True, "html": page().content()[:100000]}

def cmd_text(req):
    return {"ok": True, "text": page().inner_text("body")[:100000]}

def cmd_tabs(req):
    return {"ok": True, "pages": [{"url": pg.url, "title": pg.title()} for pg in context.pages]}

def cmd_close(req):
    if current_page and not current_page.is_closed():
        current_page.close()
    return {"ok": True}

COMMANDS = {
    "navigate": cmd_navigate, "screenshot": cmd_screenshot, "click": cmd_click,
    "fill": cmd_fill,
    "type": cmd_type, "key": cmd_key, "scroll": cmd_scroll, "drag": cmd_drag,
    "eval": cmd_eval, "html": cmd_html, "text": cmd_text, "tabs": cmd_tabs, "close": cmd_close,
}

def send_json(sock, obj):
    sock.sendall((json.dumps(obj, ensure_ascii=False) + "\n").encode())

# Playwright sync API привязан к потоку запуска (greenlet), поэтому все
# команды выполняются в главном потоке. Клиентские сокеты только читаются
# неблокирующе, команды кладутся в очередь и исполняются по очереди.
import queue, select as _select

command_queue = queue.Queue()
clients = set()

def process_line(sock, line):
    line = line.strip()
    if not line:
        return
    try:
        req = json.loads(line)
        action = req.get("action")
        fn = COMMANDS.get(action)
        if fn is None:
            send_json(sock, {"error": f"unknown action: {action}"})
            return
        result = fn(req)
        result["action"] = action
        send_json(sock, result)
    except Exception as e:
        traceback.print_exc()
        send_json(sock, {"error": str(e), "trace": traceback.format_exc()[-500:]})

def main():
    global context
    headless = os.environ.get("FF_BRIDGE_HEADLESS", "false") == "true"
    print(f"[ffbridge] запуск Camoufox (headless={headless}, профиль {PROFILE_DIR})...", flush=True)
    from playwright.sync_api import sync_playwright
    with sync_playwright() as pw:
        context = pw.firefox.launch_persistent_context(
            PROFILE_DIR,
            **__import__("camoufox").launch_options(
                os=["windows"],
                locale=["ru-RU"],
                headless=headless,
                humanize=True,             # человеческие движения мыши встроены в camoufox
                i_know_what_im_doing=True,
                window=(1280, 800),
            ),
        )
        server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        server.bind(("127.0.0.1", BRIDGE_PORT))
        server.listen(4)
        server.setblocking(False)
        print(f"[ffbridge] слушает 127.0.0.1:{BRIDGE_PORT}", flush=True)
        buffers = {}
        while True:
            # принимаем новых клиентов
            try:
                conn, _ = server.accept()
                conn.setblocking(False)
                clients.add(conn)
                buffers[conn] = ""
            except BlockingIOError:
                pass
            except OSError as e:
                print(f"[ffbridge] accept failed: {e}", flush=True)
            # читаем готовые сокеты
            readable, _, _ = _select.select(list(clients), [], [], 0.05)
            for sock in readable:
                try:
                    data = sock.recv(65536)
                    if not data:
                        clients.discard(sock); buffers.pop(sock, None); sock.close(); continue
                    buffers[sock] += data.decode("utf-8", errors="replace")
                    while "\n" in buffers[sock]:
                        line, buffers[sock] = buffers[sock].split("\n", 1)
                        # выполнение на главном потоке (здесь же), ответ сразу
                        process_line(sock, line)
                except (ConnectionResetError, BrokenPipeError, OSError):
                    clients.discard(sock); buffers.pop(sock, None)
                    try:
                        sock.close()
                    except Exception:
                        pass

if __name__ == "__main__":
    main()
