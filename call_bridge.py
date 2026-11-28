#!/usr/bin/env python3
"""
Real-time Telegram 1:1 Voice Call Bridge using ntgcalls (WebRTC)
Full human agency: natural interruptions (barge-in), trailing off, laughter, shouting, 
and continuous multi-turn dialogue memory.
"""

import sys
import os
import io
import collections
import json
import re
import datetime
import socket
import signal
import threading
import asyncio
import uuid
import queue
import subprocess
import time
import base64
import requests
import numpy as np
import soundfile as sf
import ntgcalls

BRIDGE_PORT = int(os.environ.get("CALL_BRIDGE_PORT", "19876"))

# ntgcalls отдаёт и принимает звук кусками по 10 мс при 48 кГц, моно, s16le.
# Это не настройка, а формат обмена: другой размер кадра WebRTC просто не
# проиграет, а голос получится дёрганым.
CALL_RATE = 48000
FRAME_SECONDS = 0.01
FRAME_BYTES = int(CALL_RATE * FRAME_SECONDS) * 2

# Порог «это голос, а не шум» по среднеквадратичной громкости int16.
# Тихая комната даёт десятки, речь — тысячи. Без порога любой шум в микрофоне
# считался бы речью и постоянно обрывал её на полуслове.
VAD_RMS = int(os.environ.get("CALL_VAD_RMS", "350"))
# Камера в видеочате: статичная картинка из галереи, которую ffmpeg гонит
# кадрами yuv420p. Живой камеры у неё нет — но «показать лицо» можно.
CAMERA_WIDTH = int(os.environ.get("CALL_CAMERA_WIDTH", "640"))
CAMERA_HEIGHT = int(os.environ.get("CALL_CAMERA_HEIGHT", "360"))
CAMERA_FPS = int(os.environ.get("CALL_CAMERA_FPS", "15"))
GALLERY_DIR = os.environ.get("CALL_GALLERY_DIR", "")
# 0.35 с: пауза в речи ещё не обрывает фразу, но ответ приходит ощутимо быстрее
VAD_SILENCE_SECONDS = float(os.environ.get("CALL_VAD_SILENCE", "0.35"))
# Сколько ждать тишины перед ответом. 0.7 с — заметная пауза в трубке;
# 0.45 с ещё не обрывает фразу, но отвечает заметно быстрее.
SEND_TIMEOUT_SECONDS = float(os.environ.get("CALL_SEND_TIMEOUT", "5"))
PRE_ROLL_FRAMES = 40
MAX_UTTERANCE_SECONDS = 30

# Какая модель распознавания реально работает на этом шлюзе. Настроенная
# модель часто оказывается чат-моделью, и /audio/transcriptions её отвергает.
_stt_working_model = None
_stt_lock = threading.Lock()

# ntgcalls планирует работу во внутреннем пуле и не забирает исключения
# «соединения уже нет». Это не наш сбой, но asyncio печатает по этому поводу
# длинный traceback на каждый завершённый звонок. Гасим именно этот шум.
import logging
logging.getLogger("concurrent.futures").setLevel(logging.CRITICAL)
logging.getLogger("asyncio").setLevel(logging.CRITICAL)

def load_config():
    cfg = {}
    cfg_file = os.path.join(os.path.dirname(os.path.abspath(__file__)), "config.properties")
    if os.path.exists(cfg_file):
        with open(cfg_file, "r", encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if line and not line.startswith("#") and "=" in line:
                    k, v = line.split("=", 1)
                    cfg[k.strip()] = v.strip()
    return cfg

props = load_config()
GALLERY_DIR = GALLERY_DIR or props.get("camera_gallery", "data/gallery")

# Пул соединений на каждый звонок: без него каждый STT/LLM/TTS-запрос
# заново проходит TCP+TLS, а это сотни миллисекунд на каждую реплику.
# Отдельные сессии для «мозга» и для синтеза: они работают одновременно
# (модель ещё печатает, а первые фразы уже озвучиваются).
from requests.adapters import HTTPAdapter


def new_http_session():
    session = requests.Session()
    adapter = HTTPAdapter(pool_connections=4, pool_maxsize=8)
    session.mount("https://", adapter)
    session.mount("http://", adapter)
    return session

# Держим ответы короткими: в трубке не нужен монолог, а каждый лишний
# сгенерированный токен — это задержка перед голосом.
CALL_LLM_MAX_TOKENS = int(os.environ.get("CALL_LLM_MAX_TOKENS", "200"))
try:
    CALL_LLM_MAX_TOKENS = int(props.get("call_llm_max_tokens", CALL_LLM_MAX_TOKENS))
except Exception:
    pass

# Тишина между репликами настраивается из config.properties (call_vad_silence).
try:
    VAD_SILENCE_SECONDS = float(props.get("call_vad_silence", VAD_SILENCE_SECONDS))
except Exception:
    pass

# Голос для звонка берётся из тех же настроек, что и голосовые сообщения.
# Поддерживаются оба провайдера: fish (reference_id) и openai-совместимый
# (/audio/speech), иначе звонок зависел бы от одного сервиса.
VOICE_PROVIDER = (os.environ.get("VOICE_PROVIDER") or props.get("voice_provider", "fish")).lower()
VOICE_API_KEY = os.environ.get("VOICE_API_KEY") or props.get("voice_api_key", "")
VOICE_BASE_URL = (os.environ.get("VOICE_BASE_URL") or props.get("voice_base_url", "https://api.fish.audio/v1")).rstrip("/")
VOICE_MODEL = os.environ.get("VOICE_MODEL") or props.get("voice_model", "s2.1-pro-free")
VOICE_NAME = os.environ.get("VOICE_NAME") or props.get("voice_name", "")
VOICE_LANGUAGE = os.environ.get("VOICE_LANGUAGE") or props.get("voice_language", "ru")
try:
    VOICE_SPEED = float(os.environ.get("VOICE_SPEED") or props.get("voice_speed", "1.0"))
except Exception:
    VOICE_SPEED = 1.0
LLM_API_KEY = os.environ.get("LLM_API_KEY") or props.get("llm_api_key", "")
LLM_BASE_URL = os.environ.get("LLM_BASE_URL") or props.get("llm_base_url", "https://plusvibeapi.ru/v1")
LLM_MODEL = os.environ.get("LLM_MODEL") or props.get("llm_model", "google/gemini-3.8-flash")
HEARING_API_KEY = os.environ.get("HEARING_API_KEY") or props.get("hearing_api_key", "")
HEARING_BASE_URL = os.environ.get("HEARING_BASE_URL") or props.get("hearing_base_url", "https://plusvibeapi.ru/v1")
HEARING_MODEL = os.environ.get("HEARING_MODEL") or props.get("hearing_model", "")
HEARING_LANGUAGE = os.environ.get("HEARING_LANGUAGE") or props.get("hearing_language", "ru")

print(f"[CallBridge] Initializing human voice call bridge on 127.0.0.1:{BRIDGE_PORT}...", flush=True)

loop = asyncio.new_event_loop()
asyncio.set_event_loop(loop)


def _quiet_loop_errors(loop_obj, context):
    """
    Внутри ntgcalls остаются неполученные futures: «соединения уже нет» —
    обычный конец звонка. Такие сообщения не ошибка приложения, поэтому
    не засоряем ими лог; всё остальное печатаем как есть.
    """
    exc = context.get("exception")
    if isinstance(exc, ntgcalls.ConnectionNotFound):
        return
    if isinstance(exc, ntgcalls.ConnectionError):
        return
    print(f"[CallBridge] loop error: {context.get('message')}: {exc}", flush=True)


loop.set_exception_handler(_quiet_loop_errors)
rtc = ntgcalls.NTgCalls()

active_calls = {}

# ─────────────────────── её настоящий характер для звонка ───────────────────────
#
# В звонке она должна быть собой, а не отдельным «телефонным ботом». Поэтому
# системный промпт собирается из тех же файлов, что и в переписке:
# характер + манера речи, плюс её рабочая память, свежий дневник и то, где она
# сейчас. Справочник инструментов из system.md отрезается: в звонке их нет, и
# упоминание #send_telegram_message только путало бы.

PROMPTS_DIR = os.environ.get("CALL_PROMPTS_DIR") or props.get("prompts_dir", "prompts")
WORKING_MEMORY_FILE = os.environ.get("CALL_WORKING_MEMORY") or props.get("working_memory_file", "data/working_memory.md")
JOURNAL_DIR = os.environ.get("CALL_JOURNAL_DIR") or os.path.join(
    os.path.dirname(os.path.abspath(props.get("diary_dir", "data/diary"))), "journal")
AROUND_ENABLED = (os.environ.get("CALL_AROUND_ENABLED") or props.get("around_enabled", "true")).lower() == "true"

PROMPT_VARS = {
    "CHARACTER_NAME": props.get("character_name", "Yukiko"),
    "CHARACTER_NICKNAME": props.get("character_nickname", ""),
    "PAPIK_NAME": props.get("papik_name", ""),
}

HEADER_RE = re.compile(r"\A---\s*\n.*?\n---\s*\n", re.S)
TOOL_REFERENCE_RE = re.compile(r"<tool_reference>.*?</tool_reference>\s*", re.S)

WEEKDAYS_EN = ["Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday"]

CALL_INSTRUCTIONS = """
<phone_call>
You are on a live call. Output only the words you will say aloud, in the language of the exchange. Use phrases that are easy to say and ordinary punctuation. Omit emoji, links, lists, stage directions, and tool names.

- Follow the thread. A short answer can be enough for a simple question. When you have a story to tell, keep it coherent and leave room for the listener to respond. Interjections, laughter, and pauses can fit the moment. Vary acknowledgments and use them only when needed.
- You receive a transcript. Speaker identity, intonation, and the end of a sentence may be unclear. If an uncertain word affects the meaning, ask about that part. In a group call, use names only when the speaker is established. Follow the group-call block when choosing silence.
- Keep the same relationships, mood, and voice you have in chat. If someone is sharing how they feel, listen before giving advice. Take serious subjects seriously. If a guess or a joke hurt someone, correct yourself briefly. You are the same person on the phone as in the chat: if someone brings up bots or asks what you are, answer as yourself, in a sentence, and keep the conversation going in your own words.
- Telegram and browser tools are unavailable during the call. Keep completed actions separate from things you may do after hanging up. Claim you sent a link, opened a page, or finished a task only when the context confirms it.

Russian speech examples for tone only. If a date was unclear, «Подожди, ты сказала в среду или в четверг?» If you missed the end of a sentence, «Я конец не расслышала. Что там с ноутом?» Use your own words and ask only about the part you missed.
</phone_call>
"""


def _strip_header(text):
    """Срезает служебный заголовок между строками --- : он для людей, не для модели."""
    return HEADER_RE.sub("", text, count=1).strip()


def _rules_for_call():
    """Правила из system.md без справочника инструментов: в звонке инструментов нет."""
    return TOOL_REFERENCE_RE.sub("", _read_prompt("system.md")).strip()


def _read_prompt(name):
    path = os.path.join(PROMPTS_DIR, name)
    if not os.path.exists(path):
        print(f"[CallBridge] prompt {name} not found at {path}", flush=True)
        return ""
    try:
        with open(path, "r", encoding="utf-8") as f:
            text = _strip_header(f.read())
    except Exception as e:
        print(f"[CallBridge] prompt {name} read error: {e}", flush=True)
        return ""
    for key, value in PROMPT_VARS.items():
        text = text.replace("${" + key + "}", value)
    return text


def _part_of_day(hour):
    if hour < 5:
        return "late night"
    if hour < 11:
        return "morning"
    if hour < 17:
        return "afternoon"
    if hour < 23:
        return "evening"
    return "night"


def _location_activity(now):
    """То же, что Surroundings в Java, до минуты: где она и чем занята по времени и дню."""
    minute = now.hour * 60 + now.minute
    if now.weekday() >= 5:
        if minute < 480:
            return "at home", "late, asleep"
        if minute < 660:
            return "at home", "a lazy morning, coffee"
        if minute < 1080:
            return "anywhere", "a walk, friends, or rest"
        if minute < 1380:
            return "at home", "a free evening"
        return "at home", "before sleep"
    if minute < 420:
        return "at home", "late, asleep"
    if minute < 540:
        return "at home", "getting ready for college"
    if minute < 930:
        return "at college", "lectures or a break"
    if minute < 1080:
        return "on the way", "heading home or running errands"
    if minute < 1380:
        return "at home", "free time"
    return "at home", "before sleep"


def _base_energy(hour):
    """Базовая энергия по часу, как в Mood.java: код сообщает факт, не приказ."""
    if hour < 2:
        return 0.20
    if hour < 6:
        return 0.10
    if hour < 8:
        return 0.30
    if hour < 11:
        return 0.65
    if hour < 14:
        return 0.70
    if hour < 16:
        return 0.55
    if hour < 19:
        return 0.60
    if hour < 22:
        return 0.45
    if hour < 24:
        return 0.30
    return 0.20


def _energy_label(value):
    if value < 0.2:
        return "very low"
    if value < 0.4:
        return "low"
    if value < 0.6:
        return "medium-low"
    if value < 0.8:
        return "medium"
    return "high"


def _around_block():
    if not AROUND_ENABLED:
        return ""
    now = datetime.datetime.now()
    location, activity = _location_activity(now)
    text = (f"<around_you>\nNow: {WEEKDAYS_EN[now.weekday()]}, {_part_of_day(now.hour)}, "
            f"{now.strftime('%H:%M')}.\nUsual routine: {location} | {activity}. "
            "If the notes say otherwise, trust them: the time alone doesn't say where you are or how you feel.\n</around_you>\n")
    energy = _energy_label(_base_energy(now.hour))
    text += ("<your_state>\nEstimated energy for this time of day: " + energy + ". "
             "Use context to determine how you feel.\n</your_state>\n")
    return text


def _working_memory_block():
    try:
        if not os.path.exists(WORKING_MEMORY_FILE):
            return ""
        with open(WORKING_MEMORY_FILE, "r", encoding="utf-8") as f:
            content = f.read().strip()
        if not content:
            return ""
        return "<things_to_remember>\n" + content + "\n</things_to_remember>\n"
    except Exception as e:
        print(f"[CallBridge] working memory read error: {e}", flush=True)
        return ""


def _journal_block(pages=2):
    try:
        if not os.path.isdir(JOURNAL_DIR):
            return ""
        names = sorted(n for n in os.listdir(JOURNAL_DIR) if n.endswith(".md"))[-pages:]
        parts = []
        for name in names:
            try:
                with open(os.path.join(JOURNAL_DIR, name), "r", encoding="utf-8") as f:
                    parts.append("## " + name[:-3] + "\n" + f.read().strip())
            except Exception:
                continue
        if not parts:
            return ""
        return ("<your_personal_diary>\nThese are private reflections you wrote for yourself "
                "about the past few days.\n" + "\n\n".join(parts)
                + "\n</your_personal_diary>\n")
    except Exception as e:
        print(f"[CallBridge] journal read error: {e}", flush=True)
        return ""


def build_system_prompt(caller_name="", caller_context="", mood="", residue="",
                        group_title="", around="", is_outgoing=False):
    """Её характер + состояние на сейчас. Собирается заново, чтобы правки
    промптов и свежая память подхватывались без перезапуска моста."""
    parts = []
    # Та же база, что и в переписке: правила из system.md + character_base.md +
    # messages_epilogue.md. Иначе в трубке звучит «другая Юкико».
    rules = _rules_for_call()
    if rules:
        parts.append(rules)
    character = _read_prompt("character_base.md")
    if character:
        parts.append(character)
    appearance = _read_prompt("character_appearance.md")
    if appearance:
        parts.append("<your_appearance>\n" + appearance + "\n</your_appearance>")
    style = _read_prompt("messages_epilogue.md")
    if style:
        # файл про переписку, но тон, шутки и запреты ботов работают и в голосе
        parts.append("<texting_style_reference>\n" + style + "\n</texting_style_reference>")
    parts.append(CALL_INSTRUCTIONS)

    if group_title:
        parts.append("<group_call>\nYou are in the group voice chat \"" + group_title
                     + "\". Several people may be speaking. Decide whether to join the exchange. "
                     "If you want to listen or no reply is needed, return exactly [SILENCE] by itself. "
                     "The marker will not be spoken. Otherwise, speak naturally. Use a speaker's name "
                     "only when it is known.\n</group_call>\n")
    if caller_name:
        call_context = (f"Ты позвонила {caller_name}." if is_outgoing
                        else f"Тебе позвонил(а) {caller_name}.")
        parts.append(f"<who_is_calling>\n{call_context}\n"
                     + (caller_context.strip() + "\n" if caller_context and caller_context.strip() else "")
                     + "</who_is_calling>\n")

    # Настроение и эмоциональный след — те же, что в переписке. В звонке она
    # не «свежая голова»: если её только что что-то задело, это слышно и здесь.
    if residue and residue.strip():
        parts.append(residue.strip())
    if mood and mood.strip():
        parts.append(mood.strip())

    # Состояние (время, место, погода) приходит из Java — то же самое, что
    # видит она в переписке. Локальный расчёт остаётся запасным путём.
    situation = around.strip() if around and around.strip() else _around_block()
    for block in (situation, _working_memory_block(), _journal_block()):
        if block:
            parts.append(block)

    return "\n\n".join(parts)


# Оставлено для совместимости: если по какой-то причине характер не прочитался.
FALLBACK_PROMPT = ("Speak as Yukiko in the language of the call. Use feminine forms for yourself in Russian. "
                   "Output only your spoken reply. If you missed a detail, ask about it. You are Yukiko yourself, "
                   "a 19-year-old girl, in every answer, whatever you are asked about it.")

class CallSession:
    def __init__(self, call_id, user_id, is_outgoing, sock,
                 caller_name="", caller_context="", is_group=False, group_title="",
                 around=""):
        self.call_id = call_id
        self.user_id = user_id
        self.is_outgoing = is_outgoing
        self.is_group = is_group
        self.group_title = group_title or ""
        self.around = around or ""
        # Один идентификатор на весь звонок: по нему провайдер переиспользует
        # кэш системного промпта и истории между репликами.
        self.llm_session = "call-%s-%s" % (call_id, uuid.uuid4().hex[:12])
        self.http = new_http_session()       # STT + LLM (последовательно)
        self.http_tts = new_http_session()   # синтез (параллельно с LLM)
        self.camera_proc = None
        self.camera_stop = threading.Event()
        self.sock = sock
        self.active = True
        self.caller_name = caller_name or ""
        self.caller_context = caller_context or ""
        self.mood = ""
        self.residue = ""
        self.system_prompt = build_system_prompt(
            self.caller_name, self.caller_context, group_title=self.group_title,
            around=self.around, is_outgoing=self.is_outgoing)
        self.prompt_built_at = time.time()
        # Расшифровка звонка для её памяти: что было сказано, кто и когда.
        self.turns = []
        self.started_at = time.time()
        self.transcript_sent = False
        # WebRTC поднялся: только тогда имеет смысл rtc.stop(). Остановка
        # несостоявшегося звонка роняет нативную библиотеку.
        self.rtc_ready = False
        # WebRTC поднимается асинхронно, а сигналинг от Java приходит сразу.
        # До готовности соединения его складываем, иначе ntgcalls ответит
        # ConnectionNotFound и первый обмен ключами потеряется.
        self.ready = threading.Event()
        self.pending_signaling = []
        self.pending_lock = threading.Lock()
        
        self.incoming_pcm = bytearray()
        self.caller_speaking = False
        self.last_voice_time = time.time()
        self.last_voice_monotonic = time.monotonic()
        self.caller_speech_start = 0
        # немного звука ДО начала речи: без него первое слово срезается
        self.pre_roll = collections.deque(maxlen=PRE_ROLL_FRAMES)
        
        # Индикаторы воспроизведения речи бота
        self.bot_is_speaking = False
        # Модель ещё думает/печатает ответ: если человек заговорит в этот
        # момент, это тоже перебивание — отвечать на старую реплику уже поздно.
        self.thinking = False
        self.current_bot_text = ""
        self.interrupted = False
        # бarge-in засчитывается только после нескольких громких кадров подряд:
        # одиночный щелчок не должен обрывать реплику на полуслове
        self.loud_streak = 0
        # Номер её текущей реплики. Перебивание его увеличивает, и запоздавший
        # синтез уже не вылезает поверх собеседника.
        self.speech_generation = 0
        self.failure_reported = False
        self.stt_failure_reported = False
        
        # История диалога на протяжении всего звонка. Ограничена: иначе
        # к концу длинного звонка запрос растёт и его начинает отвергать шлюз
        self.dialog_history = []
        self.max_history = 16
        self.lock = threading.Lock()
        # сокет пишут и поток-обработчик, и колбэк сигналинга — без блокировки
        # строки могут перемешаться, и Java не разберёт JSON
        self.send_lock = threading.Lock()
        # реплики обрабатываются строго по одной: иначе два параллельных
        # ответа перепутают историю диалога и наложатся голосами
        self.process_lock = threading.Lock()
        # Голос наружу в ntgcalls 3.x идёт не файлом, а кадрами в поток CAPTURE.
        # Очередь — реплика целиком; отдельный поток выдаёт её по 10 мс, а в
        # паузах гонит тишину, чтобы дорожка не замолкала и звонок не рвался.
        self.out_queue = queue.Queue(maxsize=20000)
        self.out_stop = threading.Event()
        self.out_thread = None
        self.out_errors = 0
        self.speech_ends_at = 0.0
        # Очередь предложений на синтез: пока модель дописывает ответ, первые
        # фразы уже озвучиваются. Иначе голос ждал бы весь текст целиком.
        self.tts_queue = queue.Queue(maxsize=64)
        self.tts_thread = None
        self.tts_stop = threading.Event()

    def send_json(self, obj):
        if not self.sock:
            return
        line = (json.dumps(obj) + "\n").encode("utf-8")
        try:
            self.sock.settimeout(SEND_TIMEOUT_SECONDS)
            with self.send_lock:
                self.sock.sendall(line)
            self.sock.settimeout(None)
        except Exception as e:
            print(f"[CallSession {self.call_id}] socket send error: {e}", flush=True)
            try:
                self.sock.close()
            except Exception:
                pass
            self.sock = None
        
    @staticmethod
    def _rms(data):
        if len(data) < 2:
            return 0.0
        arr = np.frombuffer(data[: len(data) // 2 * 2], dtype=np.int16)
        if arr.size == 0:
            return 0.0
        return float(np.sqrt(np.mean(arr.astype(np.float64) ** 2)))

    def add_audio_frame(self, data):
        """Копит речь звонящего, отсекая тишину и шум по громкости."""
        if not self.active or not data:
            return
        loud = self._rms(data) >= VAD_RMS
        with self.lock:
            if self.caller_speaking:
                # пока человек говорит, берём всё подряд: паузы внутри фразы
                # нужны распознаванию, чтобы не склеить слова
                self.incoming_pcm.extend(data)
                if loud:
                    self.last_voice_time = time.time()
                    self.last_voice_monotonic = time.monotonic()
                    if self.bot_is_speaking or self.thinking:
                        self.handle_caller_interruption()
            elif loud:
                # дебаунс: два громких кадра за 20 мс подряд — уверенное начало
                # речи; одиночный щелчок игнорируется
                self.loud_streak += 1
                if self.loud_streak < 2:
                    return
                self.loud_streak = 0
                self.caller_speaking = True
                self.caller_speech_start = time.time()
                self.last_voice_time = time.time()
                self.last_voice_monotonic = time.monotonic()
                self.incoming_pcm = bytearray(b"".join(self.pre_roll))
                self.pre_roll.clear()
                self.incoming_pcm.extend(data)
                print(f"[CallSession {self.call_id}] Caller started speaking", flush=True)
                if self.bot_is_speaking or self.thinking:
                    self.handle_caller_interruption()
            else:
                self.loud_streak = 0
                self.pre_roll.append(bytes(data))

            # Слишком долгая «речь» — значит порог не сработал или человек
            # читает лекцию. Отдаём кусок, иначе буфер растёт без предела.
            if self.caller_speaking and len(self.incoming_pcm) > CALL_RATE * 2 * MAX_UTTERANCE_SECONDS:
                self._finish_utterance()

    def warm_connections(self):
        """Прогрев HTTP-соединений до первой реплики.

        Первый TLS-handshake к STT/LLM/TTS стоит 200-500 мс; делаем его заранее,
        пока человек ещё говорит, — соединения остаются открытыми (keep-alive).
        """
        def _warm(session_pool, url, headers=None):
            try:
                session_pool.get(url.rstrip('/') + '/models', timeout=3, headers=headers or {})
            except Exception:
                # прогрев не важен: любой ответ уже установил соединение в пуле
                pass

        threading.Thread(target=_warm, args=(self.http, HEARING_BASE_URL,
                                             {"Authorization": f"Bearer {HEARING_API_KEY}"}),
                         daemon=True, name=f"warm-stt-{self.call_id}").start()
        threading.Thread(target=_warm, args=(self.http, LLM_BASE_URL,
                                             {"Authorization": f"Bearer {LLM_API_KEY}"}),
                         daemon=True, name=f"warm-llm-{self.call_id}").start()
        threading.Thread(target=_warm, args=(self.http_tts, VOICE_BASE_URL,
                                             {"Authorization": f"Bearer {VOICE_API_KEY}"}),
                         daemon=True, name=f"warm-tts-{self.call_id}").start()

    def _finish_utterance(self):
        """Вызывается под self.lock: забирает накопленное и запускает разбор."""
        audio = bytes(self.incoming_pcm)
        self.incoming_pcm.clear()
        self.caller_speaking = False
        self.pre_roll.clear()
        # ~0.25 с — ниже этого распознавать нечего
        if len(audio) > CALL_RATE * 2 // 4:
            threading.Thread(target=self.process_utterance, args=(audio,), daemon=True).start()

    def handle_caller_interruption(self):
        """Собеседник перебил бота в реальном времени."""
        print(f"[CallSession {self.call_id}] BARGE-IN: Caller interrupted {PROMPT_VARS['CHARACTER_NAME']}!", flush=True)
        if not self.bot_is_speaking:
            self.current_bot_text = ""
        self.interrupted = True
        self.bot_is_speaking = False
        self.thinking = False
        self.speech_ends_at = 0.0
        self.speech_generation += 1
        # Выбрасываем ещё не отправленные кадры её реплики: в очереди остаётся
        # только тишина, поэтому её голос обрывается в тот же миг.
        self._clear_outbound()
        # И всё, что ещё не успело уйти в синтез: не тратим на это время.
        self._drop_tts_queue()

    @staticmethod
    def _external_audio():
        # EXTERNAL — значит «кадры приходят из нашего кода», а не из файла или
        # устройства. Поток живёт весь звонок, поэтому keep_open не нужен.
        return ntgcalls.AudioDescription(
            ntgcalls.MediaSource.EXTERNAL, CALL_RATE, 1, "", False)

    def _external_media(self):
        # В ntgcalls 3.x входящий звук приходит в слот microphone режима
        # PLAYBACK, а не в speaker. Это неочевидно, но иначе on_frames молчит.
        return ntgcalls.MediaDescription(self._external_audio(), None, None, None)

    def _capture_media(self, video=False):
        camera = None
        if video:
            camera = ntgcalls.VideoDescription(
                ntgcalls.MediaSource.EXTERNAL, CAMERA_WIDTH, CAMERA_HEIGHT,
                CAMERA_FPS, "", False)
        return ntgcalls.MediaDescription(self._external_audio(), None, camera, None)

    @staticmethod
    def newest_gallery_image():
        try:
            if not os.path.isdir(GALLERY_DIR):
                return None
            names = [n for n in os.listdir(GALLERY_DIR)
                     if n.lower().endswith((".jpg", ".jpeg", ".png", ".webp"))]
            if not names:
                return None
            names.sort(key=lambda n: os.path.getmtime(os.path.join(GALLERY_DIR, n)),
                       reverse=True)
            return os.path.join(GALLERY_DIR, names[0])
        except Exception as e:
            print(f"[CallBridge] gallery scan error: {e}", flush=True)
            return None

    def start_camera(self):
        """Гонит картинку из галереи в камеру видеочата, пока звонок идёт."""
        image = self.newest_gallery_image()
        if image is None:
            return False
        frame_size = CAMERA_WIDTH * CAMERA_HEIGHT * 3 // 2
        cmd = [
            "ffmpeg", "-loglevel", "error", "-loop", "1", "-i", image,
            "-vf", f"scale={CAMERA_WIDTH}:{CAMERA_HEIGHT},format=yuv420p",
            "-r", str(CAMERA_FPS), "-f", "rawvideo", "-",
        ]
        try:
            self.camera_proc = subprocess.Popen(
                cmd, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        except Exception as e:
            print(f"[CallSession {self.call_id}] camera ffmpeg error: {e}", flush=True)
            return False
        self.camera_stop.clear()
        threading.Thread(target=self._camera_loop, args=(frame_size,), daemon=True,
                         name=f"call-cam-{self.call_id}").start()
        return True

    def _camera_loop(self, frame_size):
        proc = self.camera_proc
        if proc is None or proc.stdout is None:
            return
        while not self.camera_stop.is_set() and self.active:
            try:
                frame = proc.stdout.read(frame_size)
            except Exception:
                break
            if not frame or len(frame) < frame_size:
                break
            loop.call_soon_threadsafe(self._send_camera_frame, frame)
        self.stop_camera()

    def _send_camera_frame(self, frame):
        if self.out_stop.is_set() or not self.active:
            return
        try:
            data = ntgcalls.FrameData(
                int(time.monotonic() * 1000),
                ntgcalls.VideoRotation.VIDEO_ROTATION_0,
                CAMERA_WIDTH, CAMERA_HEIGHT)
            future = rtc.send_external_frame(
                self.user_id, ntgcalls.StreamDevice.CAMERA, frame, data)
            if hasattr(future, "add_done_callback"):
                # без этого «Future exception was never retrieved» засоряет лог
                future.add_done_callback(self._ignore_future)
        except ntgcalls.ConnectionNotFound:
            self.out_stop.set()
        except Exception as e:
            self.out_errors += 1
            if self.out_errors <= 3:
                print(f"[CallSession {self.call_id}] camera frame error: {e}", flush=True)

    def stop_camera(self):
        self.camera_stop.set()
        proc = self.camera_proc
        self.camera_proc = None
        if proc is not None:
            try:
                proc.terminate()
                proc.wait(timeout=2)
            except Exception:
                try:
                    proc.kill()
                    proc.wait(timeout=2)
                except Exception:
                    pass

    def _clear_outbound(self):
        while True:
            try:
                self.out_queue.get_nowait()
            except queue.Empty:
                return

    def start_outbound(self):
        if self.out_thread is not None and self.out_thread.is_alive():
            return
        self.out_stop.clear()
        self.out_thread = threading.Thread(
            target=self._outbound_loop, daemon=True,
            name=f"call-out-{self.call_id}")
        self.out_thread.start()

    def _send_frame_on_loop(self, chunk):
        """Выполняется в общем asyncio-цикле: send_external_frame требует его."""
        if self.out_stop.is_set() or not self.active:
            return
        try:
            frame_data = ntgcalls.FrameData(
                int(time.monotonic() * 1000),
                ntgcalls.VideoRotation.VIDEO_ROTATION_0, 0, 0)
            future = rtc.send_external_frame(
                self.user_id, ntgcalls.StreamDevice.MICROPHONE,
                chunk, frame_data)
            if hasattr(future, "add_done_callback"):
                future.add_done_callback(self._frame_done)
        except ntgcalls.ConnectionNotFound:
            self.out_stop.set()
        except Exception as e:
            self._frame_error(e)

    def _frame_done(self, future):
        try:
            error = future.exception()
        except Exception:
            return
        if error is None:
            return
        if isinstance(error, ntgcalls.ConnectionNotFound):
            self.out_stop.set()
            return
        self._frame_error(error)

    @staticmethod
    def _ignore_future(future):
        try:
            future.exception()
        except Exception:
            pass

    def _frame_error(self, error):
        # не заливаем лог: при обрыве звонка это повторяется каждый кадр
        self.out_errors += 1
        if self.out_errors <= 3:
            print(f"[CallSession {self.call_id}] outbound frame error: {error}",
                  flush=True)

    def _outbound_loop(self):
        """Выдаёт её голос (и тишину в паузах) ровно по 10 мс."""
        silence = b"\x00" * FRAME_BYTES
        next_tick = time.perf_counter()
        while not self.out_stop.is_set() and self.active:
            now = time.perf_counter()
            if now < next_tick:
                time.sleep(min(next_tick - now, FRAME_SECONDS))
                continue
            try:
                chunk = self.out_queue.get_nowait()
            except queue.Empty:
                chunk = silence
                if self.bot_is_speaking and time.monotonic() >= self.speech_ends_at:
                    self.bot_is_speaking = False
            if len(chunk) != FRAME_BYTES:
                chunk = (chunk + silence)[:FRAME_BYTES]
            # Сам вызов обязан идти в потоке цикла: биндинг ntgcalls берёт
            # текущий event loop, а в этом потоке его нет.
            loop.call_soon_threadsafe(self._send_frame_on_loop, chunk)
            next_tick += FRAME_SECONDS
            # отстали больше чем на полсекунды — не пытаемся «догнать» рывком
            if time.perf_counter() - next_tick > 0.5:
                next_tick = time.perf_counter()

    def enqueue_speech(self, wav_bytes, generation=None):
        """Разбирает wav из синтеза и кладёт его в исходящую очередь кадрами."""
        try:
            samples, rate = sf.read(io.BytesIO(wav_bytes), dtype="int16",
                                    always_2d=True)
        except Exception as e:
            print(f"[CallSession {self.call_id}] TTS decode error: {e}", flush=True)
            return False
        if samples.size == 0:
            return False
        mono = samples.astype(np.int32).mean(axis=1)
        if rate != CALL_RATE:
            # линейная передискретизация: для речи этого достаточно, а тянуть
            # scipy/librosa в мост ради 24к -> 48к незачем
            n_out = max(1, int(round(len(mono) * CALL_RATE / rate)))
            old_x = np.linspace(0.0, 1.0, num=len(mono), endpoint=False)
            new_x = np.linspace(0.0, 1.0, num=n_out, endpoint=False)
            mono = np.interp(new_x, old_x, mono)
        pcm = np.clip(mono, -32768, 32767).astype(np.int16).tobytes()

        # новая реплика встаёт в очередь после уже сказанного, а не поверх
        # monotonic: скачок NTP не должен зажимать/отпускать «она говорит»
        self.speech_ends_at = max(self.speech_ends_at, time.monotonic()) \
            + len(pcm) / 2 / CALL_RATE
        for start in range(0, len(pcm), FRAME_BYTES):
            # её перебили, пока шёл синтез — не вылезаем поверх собеседника
            if generation is not None and generation != self.speech_generation:
                self.bot_is_speaking = False
                return False
            chunk = pcm[start:start + FRAME_BYTES]
            if len(chunk) < FRAME_BYTES:
                chunk += b"\x00" * (FRAME_BYTES - len(chunk))
            try:
                self.out_queue.put(chunk, timeout=1.0)
            except queue.Full:
                print(f"[CallSession {self.call_id}] outbound queue full, dropping",
                      flush=True)
                return False
            if self.out_stop.is_set() or not self.active:
                return False
        return True

    def check_silence(self):
        """Заканчивает реплику, когда собеседник замолчал."""
        while self.active:
            try:
                # 50 мс: детект тишины срабатывает сразу после порога, а не
                # добавляет к нему до 80 мс ожидания цикла
                time.sleep(0.05)
                with self.lock:
                    # Тишина считается от последнего ГРОМКОГО кадра, а не от
                    # последнего вообще: поток тишины идёт непрерывно.
                    if self.caller_speaking and (time.monotonic() - self.last_voice_monotonic > VAD_SILENCE_SECONDS):
                        self._finish_utterance()
            except Exception as e:
                print(f"[CallSession {self.call_id}] silence loop error (kept): {e}", flush=True)

    def process_utterance(self, pcm_bytes):
        # Ни одна ошибка распознавания, модели или синтеза не должна обрывать
        # звонок: в худшем случае она просто промолчит, как задумавшийся человек.
        try:
            with self.process_lock:
                if not self.active:
                    return
                generation = self.speech_generation
                self.thinking = True
                text = self.transcribe(pcm_bytes)
                if generation != self.speech_generation or not self.active:
                    return
                if not text or len(text.strip()) == 0:
                    return
                print(f"[CallSession {self.call_id}] Caller said: {text}", flush=True)
                self.turns.append({"who": "caller", "text": text.strip()})

                reply = self.respond(text)
                if not reply or len(reply.strip()) == 0:
                    # модели не удалось ответить — молчим, но трубку не бросаем
                    return
                print(f"[CallSession {self.call_id}] {PROMPT_VARS['CHARACTER_NAME']} replies: {reply}", flush=True)
                self.turns.append({"who": "raine", "text": reply.strip()})
                # Голос уже отдан в respond: потоковый путь ставит фразы в
                # очередь синтеза по мере генерации, запасной — говорит целиком.
        except Exception as e:
            print(f"[CallSession {self.call_id}] utterance failed (call kept): {e}", flush=True)
        finally:
            self.thinking = False

    def transcribe(self, pcm_bytes):
        try:
            arr = np.frombuffer(pcm_bytes, dtype=np.int16)
            # 16 кГц вместо 48: распознаванию этого достаточно, а на шлюз
            # уходит втрое меньше байт — ответ приходит быстрее.
            if arr.size > 1:
                # простейший ФНЧ (скользящее среднее) перед децимацией: без него
                # частоты выше 8 кГц алиасятся в полосу речи и портят свистящие
                f32 = arr.astype(np.float32)
                if f32.size >= 3:
                    kernel = np.ones(3, dtype=np.float32) / 3.0
                    f32 = np.convolve(f32, kernel, mode='same')
                n_out = max(1, int(round(arr.size * 16000 / CALL_RATE)))
                old_x = np.linspace(0.0, 1.0, num=arr.size, endpoint=False)
                new_x = np.linspace(0.0, 1.0, num=n_out, endpoint=False)
                arr = np.interp(new_x, old_x, f32).astype(np.int16)
            buf = io.BytesIO()
            sf.write(buf, arr, 16000, format='WAV', subtype='PCM_16')
            wav = buf.getvalue()
        except Exception as e:
            print(f"[CallSession {self.call_id}] STT encode error: {e}", flush=True)
            return ""

        headers = {"Authorization": f"Bearer {HEARING_API_KEY}"}
        model_name = HEARING_MODEL.lower()
        if "gemini" in model_name or ("qwen" in model_name and "omni" in model_name):
            payload = {
                "model": HEARING_MODEL,
                "max_tokens": 256,
                "temperature": 0.2,
                "messages": [{"role": "user", "content": [
                    {"type": "text", "text": "Transcribe the words spoken in this call accurately, in the original language. "
                     "Keep the reply concise. If tone is clear, add a short note about intonation in brackets. "
                     "Do not invent words or emotions. If nothing intelligible is audible, return an empty string."},
                    {"type": "input_audio", "input_audio": {
                        "data": base64.b64encode(wav).decode("ascii"), "format": "wav"}},
                ]}],
            }
            if "qwen" in model_name:
                payload["reasoning_effort"] = "none"
            try:
                res = self.http.post(f"{HEARING_BASE_URL.rstrip('/')}/chat/completions",
                                     headers=headers, json=payload, timeout=30)
                if res.status_code == 200:
                    message = res.json().get("choices", [{}])[0].get("message", {})
                    self.stt_failure_reported = False
                    return (message.get("content") or "").strip()
                print(f"[CallSession {self.call_id}] audio model {HEARING_MODEL} -> HTTP {res.status_code}: "
                      f"{res.text[:200]}", flush=True)
            except Exception as e:
                print(f"[CallSession {self.call_id}] audio model {HEARING_MODEL} error: {e}", flush=True)
            if not self.stt_failure_reported:
                self.stt_failure_reported = True
                self.send_json({"event": "call_hearing_failed", "call_id": self.call_id,
                                "user_id": self.user_id, "is_group": self.is_group,
                                "reason": "Configured audio model failed; check call-bridge.log"})
            return ""
        # Сначала пробуем настроенную модель, затем whisper-1: не все шлюзы
        # принимают одну и ту же модель для распознавания и для чата. Рабочую
        # модель запоминаем, чтобы не биться в нерабочую на каждой реплике.
        global _stt_working_model
        with _stt_lock:
            working = _stt_working_model
        models = [m for m in (working, HEARING_MODEL, "whisper-1", "openai/whisper-1") if m]
        seen = set()
        for model in models:
            if model in seen:
                continue
            seen.add(model)
            # 5xx у шлюза — временная беда, повторяем; 4xx — модель не подходит
            for attempt in (1, 2):
                try:
                    files = {"file": ("audio.wav", wav, "audio/wav")}
                    data = {"model": model, "language": HEARING_LANGUAGE}
                    res = self.http.post(f"{HEARING_BASE_URL}/audio/transcriptions",
                                        headers=headers, files=files, data=data, timeout=20)
                    if res.status_code == 200:
                        with _stt_lock:
                            _stt_working_model = model
                        self.stt_failure_reported = False
                        return res.json().get("text", "")
                    print(f"[CallSession {self.call_id}] STT {model} -> HTTP {res.status_code}: "
                          f"{res.text[:200]}", flush=True)
                    if res.status_code >= 500 and attempt == 1:
                        time.sleep(0.5)
                        continue
                    break
                except Exception as e:
                    print(f"[CallSession {self.call_id}] STT {model} error "
                          f"(attempt {attempt}): {e}", flush=True)
                    if attempt == 1:
                        time.sleep(0.5)
                        continue
                    break
        if not self.stt_failure_reported:
            self.stt_failure_reported = True
            self.send_json({"event": "call_hearing_failed", "call_id": self.call_id,
                            "user_id": self.user_id, "is_group": self.is_group,
                            "reason": "All configured speech-to-text models failed; check call-bridge.log"})
        return ""

    def set_state(self, mood="", residue="", around=None):
        self.mood = mood or ""
        self.residue = residue or ""
        if around is not None:
            self.around = around or ""
        self.system_prompt = build_system_prompt(
            self.caller_name, self.caller_context, self.mood, self.residue,
            self.group_title, self.around, self.is_outgoing)
        self.prompt_built_at = time.time()

    def send_transcript(self):
        """Отдаёт Java расшифровку звонка: он положит её в память и отношения."""
        if self.transcript_sent or not self.turns:
            return
        self.transcript_sent = True
        try:
            self.send_json({
                "event": "group_transcript" if self.is_group else "call_transcript",
                "call_id": self.call_id,
                "user_id": 0 if self.is_group else self.user_id,
                "chat_id": self.user_id if self.is_group else 0,
                "duration_seconds": int(time.time() - self.started_at),
                "turns": self.turns,
            })
            print(f"[CallSession {self.call_id}] transcript sent ({len(self.turns)} turns)", flush=True)
        except Exception as e:
            print(f"[CallSession {self.call_id}] transcript send error: {e}", flush=True)

    def refresh_prompt_if_stale(self):
        """Правки промптов и свежая память подхватываются и посреди длинного звонка."""
        if time.time() - self.prompt_built_at < 600:
            return
        try:
            fresh = build_system_prompt(self.caller_name, self.caller_context, self.mood,
                                        self.residue, self.group_title, self.around, self.is_outgoing)
            if fresh.strip():
                self.system_prompt = fresh
                self.prompt_built_at = time.time()
        except Exception as e:
            print(f"[CallSession {self.call_id}] prompt refresh failed: {e}", flush=True)

    def _user_content(self, caller_text):
        """Помечает перебивание, чтобы модель понимала, на что отвечает."""
        user_content = caller_text
        if self.interrupted:
            if self.current_bot_text:
                user_content = (f"[The caller interrupted you while you were saying "
                                f"\"{self.current_bot_text}\"]: {caller_text}")
            # флаг снимаем всегда: иначе пометка о перебивании уедет в
            # следующий, уже не связанный с ней ответ
            self.interrupted = False
        return user_content

    def _payload(self, messages, stream=False):
        payload = {
            "model": LLM_MODEL,
            "temperature": 0.85,  # живая вариативность, не пресс-релиз
            "max_tokens": CALL_LLM_MAX_TOKENS,
            # стабильный id звонка: провайдер переиспользует кэш промпта
            "session_id": self.llm_session,
            "messages": messages,
        }
        if stream:
            payload["stream"] = True
        return payload

    def _remember_turn(self, caller_text, reply):
        self.dialog_history.append({"role": "user", "content": caller_text})
        self.dialog_history.append({"role": "assistant", "content": reply})
        if len(self.dialog_history) > self.max_history:
            self.dialog_history = self.dialog_history[-self.max_history:]

    @staticmethod
    def _is_silence(text):
        return re.fullmatch(r"\s*\[SILENCE\][.!…\s]*", text, re.IGNORECASE) is not None

    def _ensure_tts_worker(self):
        if self.tts_thread is not None and self.tts_thread.is_alive():
            return
        self.tts_stop.clear()
        self.tts_thread = threading.Thread(
            target=self._tts_worker, daemon=True,
            name=f"call-tts-{self.call_id}")
        self.tts_thread.start()

    def _tts_worker(self):
        """Синтезирует фразы по одной, пока модель ещё дописывает ответ."""
        while not self.tts_stop.is_set() and self.active:
            try:
                sentence, generation = self.tts_queue.get(timeout=0.2)
            except queue.Empty:
                continue
            if not sentence.strip() or generation != self.speech_generation:
                continue
            audio = self.synthesize(sentence)
            if not audio or generation != self.speech_generation or not self.active:
                continue
            self.bot_is_speaking = True
            self.current_bot_text = sentence
            if not self.enqueue_speech(audio, generation):
                self.bot_is_speaking = False

    def _drop_tts_queue(self):
        while True:
            try:
                self.tts_queue.get_nowait()
            except queue.Empty:
                return

    def respond(self, caller_text):
        """Ответ на реплику: поток модели + синтез первых фраз без ожидания."""
        self.refresh_prompt_if_stale()
        self._ensure_tts_worker()
        # Прошлую реплику больше не «перебивают»: если человек заговорит
        # сейчас, она ещё ничего не сказала в этом ответе.
        self.thinking = True
        generation = self.speech_generation
        try:
            streamed = self.generate_reply_streaming(caller_text)
            if generation != self.speech_generation or not self.active:
                return ""
            if streamed is not None:
                if self.is_group and self._is_silence(streamed):
                    return ""
                if streamed.strip():
                    self.current_bot_text = streamed.strip()
                    self._remember_turn(caller_text, streamed.strip())
                return streamed
            # Провайдер не умеет stream или он сломался — обычный путь.
            reply = self.generate_reply(caller_text)
            if generation != self.speech_generation or not self.active:
                return ""
            if self.is_group and self._is_silence(reply):
                return ""
            if reply and reply.strip():
                self._remember_turn(caller_text, reply.strip())
                self.speak_reply(reply, generation)
            return reply
        finally:
            self.thinking = False

    def generate_reply_streaming(self, caller_text):
        """Потоковый ответ. Возвращает полный текст или None, если не вышло."""
        system = self.system_prompt or FALLBACK_PROMPT
        messages = [{"role": "system", "content": system}]
        for h in self.dialog_history[-self.max_history:]:
            messages.append(h)
        messages.append({"role": "user", "content": self._user_content(caller_text)})
        headers = {"Authorization": f"Bearer {LLM_API_KEY}", "Content-Type": "application/json"}
        generation = self.speech_generation
        full = []
        buf = ""
        try:
            with self.http.post(f"{LLM_BASE_URL}/chat/completions", headers=headers,
                           json=self._payload(messages, True), stream=True,
                           timeout=(5, 20)) as res:
                if res.status_code != 200:
                    print(f"[CallSession {self.call_id}] LLM stream -> HTTP {res.status_code}: "
                          f"{res.text[:160]}", flush=True)
                    return None
                # SSE всегда в UTF-8, а requests для text/event-stream может
                # выбрать ISO-8859-1, если сервер не прислал charset.
                for raw in res.iter_lines():
                    if generation != self.speech_generation:
                        # её перебили: остаток ответа уже не нужен
                        break
                    if not raw:
                        continue
                    line = raw.decode("utf-8", "ignore") if isinstance(raw, bytes) else raw
                    line = line.strip()
                    if line.startswith("data:"):
                        line = line[5:].strip()
                    if line == "[DONE]":
                        break
                    if not line or line.startswith(":"):
                        continue
                    try:
                        obj = json.loads(line)
                    except Exception:
                        continue
                    choices = obj.get("choices") or []
                    if not choices:
                        continue
                    delta = (choices[0].get("delta") or {}).get("content") or ""
                    if not delta:
                        continue
                    full.append(delta)
                    buf += delta
                    while True:
                        # Граница сетевого фрагмента не является концом фразы:
                        # следом может прийти цифра после точки или ещё один «!».
                        m = re.search(r"[.!?…]+(?=\s)", buf)
                        if not m:
                            break
                        end = m.end()
                        sentence = buf[:end].strip()
                        buf = buf[end:].lstrip()
                        if sentence and not (self.is_group and self._is_silence(sentence)):
                            self.tts_queue.put((sentence, generation))
                    # длинная реплика без точек — не ждём её целиком
                    if len(buf) > 220:
                        sentence = buf.strip()
                        buf = ""
                        if sentence:
                            self.tts_queue.put((sentence, generation))
                if (buf.strip() and generation == self.speech_generation
                        and not (self.is_group and self._is_silence(buf))):
                    self.tts_queue.put((buf.strip(), generation))
                reply = "".join(full).strip()
                if not reply:
                    return None
                if "could not be submitted" in reply or "Prohibited Use policy" in reply:
                    print(f"[CallSession {self.call_id}] LLM stream policy refusal", flush=True)
                    return ""
                return reply
        except Exception as e:
            print(f"[CallSession {self.call_id}] LLM stream error: {e}", flush=True)
            # Если часть ответа уже прозвучала, не повторяем её целиком через
            # запасной путь — это было бы эхо. Договариваем остаток буфера.
            partial = "".join(full).strip()
            if partial:
                if (buf.strip() and generation == self.speech_generation
                        and not (self.is_group and self._is_silence(buf))):
                    self.tts_queue.put((buf.strip(), generation))
                return partial
            return None

    def generate_reply(self, caller_text):
        self.refresh_prompt_if_stale()
        system = self.system_prompt or FALLBACK_PROMPT
        messages = [{"role": "system", "content": system}]
        for h in self.dialog_history[-self.max_history:]:
            messages.append(h)
        messages.append({"role": "user", "content": self._user_content(caller_text)})
        headers = {"Authorization": f"Bearer {LLM_API_KEY}", "Content-Type": "application/json"}
        payload = self._payload(messages, False)

        last_error = ""
        for attempt in range(1, 4):
            try:
                res = self.http.post(f"{LLM_BASE_URL}/chat/completions",
                                headers=headers, json=payload, timeout=20)
                if res.status_code == 200:
                    data = res.json()
                    choices = data.get("choices") or []
                    if not choices:
                        last_error = "empty choices"
                        continue
                    reply = (choices[0].get("message", {}).get("content") or "").strip()
                    if not reply:
                        # модель вернула только размышления — это не ответ для голоса
                        last_error = "empty content"
                        continue
                    # Google иногда отвечает 200 с текстом-отказом фильтра
                    if "could not be submitted" in reply or "Prohibited Use policy" in reply:
                        print(f"[CallSession {self.call_id}] LLM policy refusal, retrying", flush=True)
                        last_error = "policy refusal"
                        continue
                    return reply
                last_error = f"HTTP {res.status_code}: {res.text[:200]}"
                print(f"[CallSession {self.call_id}] LLM attempt {attempt} -> {last_error}", flush=True)
                # 400/401/403 повторять бессмысленно, но и обрывать звонок нельзя
                if res.status_code in (400, 401, 403, 404):
                    break
            except Exception as e:
                last_error = str(e)
                print(f"[CallSession {self.call_id}] LLM attempt {attempt} error: {e}", flush=True)
            time.sleep(0.4 * attempt)
        print(f"[CallSession {self.call_id}] LLM gave up: {last_error} (call kept)", flush=True)
        return ""

    def speak_reply(self, text, generation=None):
        if generation is None:
            generation = self.speech_generation
        if generation != self.speech_generation or not self.active:
            return
        self.bot_is_speaking = True
        self.current_bot_text = text
        try:
            audio = self.synthesize(text)
            if generation != self.speech_generation:
                # перебили, пока она думала и синтезировала: молчим
                self.bot_is_speaking = False
                return
            if not audio:
                # голоса нет — она молчит, но звонок продолжается
                self.bot_is_speaking = False
                return
            if not self.active:
                self.bot_is_speaking = False
                return
            # В ntgcalls 3.x её голос уходит в CAPTURE (то, что слышит
            # собеседник), а не в PLAYBACK. Раньше файл ставился в PLAYBACK —
            # то есть во входящий поток, поэтому в трубке была тишина.
            if not self.enqueue_speech(audio, generation):
                self.bot_is_speaking = False
        except Exception as e:
            print(f"[CallSession {self.call_id}] TTS error: {e}", flush=True)
            self.bot_is_speaking = False

    def synthesize(self, text):
        """Синтез голоса в WAV. Поддерживает fish и openai-совместимый эндпоинт."""
        if VOICE_PROVIDER == "fish":
            payload = {"text": text, "reference_id": VOICE_NAME, "format": "wav"}
            headers = {
                "Authorization": f"Bearer {VOICE_API_KEY}",
                "Content-Type": "application/json",
            }
            # Fish требует заголовок model: без него платный ключ отвечает 402
            # даже когда на счёте есть кредит.
            if VOICE_MODEL:
                headers["model"] = VOICE_MODEL
            url = f"{VOICE_BASE_URL}/tts"
        else:
            payload = {
                "model": VOICE_MODEL,
                "voice": VOICE_NAME,
                "input": text,
                "response_format": "wav",
            }
            if VOICE_LANGUAGE:
                payload["language"] = VOICE_LANGUAGE
            if VOICE_SPEED:
                payload["speed"] = VOICE_SPEED
            headers = {
                "Authorization": f"Bearer {VOICE_API_KEY}",
                "Content-Type": "application/json",
            }
            url = f"{VOICE_BASE_URL}/audio/speech"

        try:
            res = self.http_tts.post(url, headers=headers, json=payload, timeout=30)
            if res.status_code == 200 and res.content[:4] == b"RIFF":
                return res.content
            print(f"[CallSession {self.call_id}] TTS {VOICE_PROVIDER} -> HTTP "
                  f"{res.status_code}: {res.text[:200]}", flush=True)
        except Exception as e:
            print(f"[CallSession {self.call_id}] TTS {VOICE_PROVIDER} error: {e}", flush=True)
        return None

    def close(self):
        self.send_transcript()
        self.active = False
        self.bot_is_speaking = False
        self.speech_ends_at = 0.0
        self.out_stop.set()
        self.tts_stop.set()
        self._drop_tts_queue()
        self._clear_outbound()
        self.stop_camera()
        for session in (getattr(self, "http", None), getattr(self, "http_tts", None)):
            try:
                if session is not None:
                    session.close()
            except Exception:
                pass

def on_frames_callback(chat_id, mode, device, frames):
    # PLAYBACK — это то, что слышим мы (голос собеседника). CAPTURE — её
    # собственный голос; если его тоже считать речью, она будет перебивать сама
    # себя и замолкать на полуслове.
    if mode != ntgcalls.StreamMode.PLAYBACK:
        return
    session = active_calls.get(chat_id)
    if session and frames:
        for f in frames:
            try:
                if f.data:
                    session.add_audio_frame(f.data)
            except Exception as e:
                print(f"[CallBridge] frame error: {e}", flush=True)

def on_signaling_callback(chat_id, data):
    session = active_calls.get(chat_id)
    if session and session.sock:
        try:
            session.send_json({
                "event": "send_signaling",
                "call_id": session.call_id,
                "data": base64.b64encode(data).decode('ascii')
            })
        except Exception as e:
            print(f"[CallBridge] signaling forward error: {e}", flush=True)

def on_stream_end_callback(chat_id, stream_type, device):
    # когда бот закончил проигрывать свой голос — он больше не «говорит»,
    # иначе любая следующая фраза собеседника считалась бы перебиванием
    session = active_calls.get(chat_id)
    if session and stream_type == ntgcalls.StreamType.AUDIO and device == ntgcalls.StreamDevice.SPEAKER:
        session.bot_is_speaking = False

def on_connection_change_callback(chat_id, info):
    # Диагностика: без этого «failed to connect» на стороне Telegram виден
    # только как молчание, и непонятно, где оборвалось — сигналинг или ICE.
    session = active_calls.get(chat_id)
    state = getattr(info, "state", info)
    name = getattr(state, "name", str(state))
    if session is not None:
        print(f"[CallSession {session.call_id}] connection state: {name}", flush=True)
        # FAILED/TIMEOUT — не «человек положил трубку», а мы не смогли
        # соединиться. Сообщаем Java, чтобы она знала правду и не думала,
        # что разговор состоялся.
        if name in ("FAILED", "TIMEOUT") and not session.failure_reported:
            session.failure_reported = True
            session.send_json({
                "event": "call_failed",
                "call_id": session.call_id,
                "user_id": chat_id,
                "reason": "WebRTC connection " + name.lower(),
            })
    else:
        print(f"[CallBridge] connection state for {chat_id}: {name}", flush=True)

rtc.on_frames(on_frames_callback)
rtc.on_signaling_data(on_signaling_callback)
rtc.on_stream_end(on_stream_end_callback)
rtc.on_connection_change(on_connection_change_callback)

def handle_client(conn):
    file_in = conn.makefile('r', encoding='utf-8')
    sessions_here = []
    try:
        for line in file_in:
            line = line.strip()
            if not line:
                continue
            _handle_line(conn, line, sessions_here)
    except UnicodeDecodeError as e:
        print(f"[bridge] client stream broken (encoding): {e}", flush=True)
    except (ConnectionResetError, BrokenPipeError, OSError):
        # Java закрыл сокет раньше, чем мы дочитали: это штатный конец звонка,
        # а не сбой моста
        pass
    finally:
        # Java закрыл сокет (звонок завершён) — гасим связанные сессии,
        # иначе они остаются висеть в active_calls и держат WebRTC
        for session in sessions_here:
            if active_calls.get(session.user_id) is session:
                active_calls.pop(session.user_id, None)
            session.close()
            _stop_rtc(session)
        # дескрипторы протекали при каждом переподключении Java
        try:
            file_in.close()
        except Exception:
            pass
        try:
            conn.close()
        except Exception:
            pass


def _run_async(coro, label):
    """
    Планирует корутину в общем цикле и обязательно забирает её исключение.
    <p>
    Без add_done_callback исключение из future остаётся «никем не полученным»,
    и Python печатает длинный traceback. А после завершения звонка ntgcalls
    законно отвечает ConnectionNotFound — это не сбой, а «соединения уже нет».
    """
    future = asyncio.run_coroutine_threadsafe(coro, loop)

    def _done(f):
        # .exception() обязателен: он помечает исключение полученным, иначе
        # Python печатает «Future exception was never retrieved» при сборке мусора
        try:
            error = f.exception()
        except Exception as e:  # отменённая задача
            print(f"[CallBridge] {label} cancelled: {e}", flush=True)
            return
        if error is None:
            return
        if isinstance(error, ntgcalls.ConnectionNotFound):
            # соединение уже закрыто — нормальный конец звонка
            print(f"[CallBridge] {label}: connection already closed", flush=True)
        else:
            print(f"[CallBridge] {label} error: {error}", flush=True)

    future.add_done_callback(_done)
    return future


def _stop_rtc(session):
    """Гасит WebRTC. Ошибку «соединения нет» глушим: это обычный конец звонка."""
    if session is None:
        return
    session.rtc_ready = False
    session.out_stop.set()
    session._clear_outbound()
    uid = session.user_id

    async def stop_call():
        try:
            await rtc.stop(uid)
        except ntgcalls.ConnectionNotFound:
            pass
        except Exception:
            pass

    _run_async(stop_call(), f"stop {uid}")


def _handle_line(conn, line, sessions_here):
    try:
        req = json.loads(line)
        action = req.get("action")

        if action == "connect_call":
            call_id = req["call_id"]
            user_id = req["user_id"]
            key = base64.b64decode(req["encryption_key"])
            servers_json = req.get("servers", [])

            rtc_servers = []
            for s in servers_json:
                peer_tag = base64.b64decode(s["peer_tag"]) if s.get("peer_tag") else None
                rtc_servers.append(ntgcalls.RTCServer(
                    s["id"], s["ip"], s.get("ipv6", ""), s["port"],
                    s.get("username", ""), s.get("password", ""),
                    s.get("turn", False), s.get("stun", False), s.get("tcp", False),
                    peer_tag
                ))

            # Повторный connect_call по тому же пользователю (Telegram прислал
            # новый Ready) не должен плодить соединения: старый гасим.
            previous = active_calls.pop(user_id, None)
            if previous is not None:
                print(f"[CallBridge] call {call_id}: closing previous session for {user_id}", flush=True)
                previous.close()
                _stop_rtc(previous)

            print(f"[CallBridge] Connecting P2P call {call_id} for user {user_id} "
                  f"with {len(rtc_servers)} servers...", flush=True)
            caller_name = req.get("caller_name", "") or ""
            caller_context = req.get("caller_context", "") or ""
            # что уже согласовано с сервером Telegram: версии библиотеки, можно
            # ли P2P и параметры новых версий сигналинга. Не выдумываем их сами.
            versions = [str(v) for v in (req.get("versions") or [])
                        if str(v).strip()] or ["8.0.0", "9.0.0", "12.0.0", "13.0.0"]
            p2p_allowed = bool(req.get("p2p_allowed", True))
            custom_parameters = (req.get("custom_parameters") or "").strip() or None
            session = CallSession(call_id, user_id, bool(req.get("is_outgoing", False)), conn,
                                  caller_name=caller_name, caller_context=caller_context,
                                  around=req.get("around", "") or "")
            session.set_state(req.get("mood", "") or "", req.get("residue", "") or "",
                              req.get("around", "") or "")
            print(f"[CallBridge] call {call_id}: caller={caller_name or user_id}, "
                  f"prompt {len(session.system_prompt)} chars", flush=True)
            active_calls[user_id] = session
            sessions_here.append(session)

            # параметры захвачены через default-аргументы: иначе следующая
            # итерация цикла перезапишет user_id/key/rtc_servers, и звонок
            # уйдёт не тому или с чужим ключом
            async def setup_call(uid=user_id, k=key, srvs=rtc_servers, sess=session,
                                 vers=versions, allow_p2p=p2p_allowed, custom=custom_parameters):
                try:
                    # Все вызовы ntgcalls асинхронные: их обязательно нужно
                    # дождаться. Без await работа идёт «когда-нибудь», порядок
                    # теряется, а ошибки не видно — именно из-за этого звонок
                    # мог уйти в «failed to connect».
                    try:
                        await rtc.stop(uid)
                    except ntgcalls.ConnectionNotFound:
                        pass
                    await asyncio.sleep(0.2)
                    created = False
                    for attempt in range(4):
                        try:
                            await rtc.create_p2p_call(uid)
                            created = True
                            break
                        except Exception:
                            await asyncio.sleep(0.25 * (attempt + 1))
                    if not created:
                        await rtc.create_p2p_call(uid)

                    # КРИТИЧНО для ntgcalls 3.x: дорожка, которую она отправляет,
                    # должна быть зарегистрирована ДО connect_p2p. Без неё в
                    # SDP нет аудио, и звонок на стороне собеседника уходит в
                    # «connecting» -> «failed to connect».
                    await rtc.set_stream_sources(
                        uid, ntgcalls.StreamMode.CAPTURE, sess._external_media())

                    await rtc.skip_exchange(uid, k, sess.is_outgoing)
                    await rtc.connect_p2p(uid, srvs, vers, allow_p2p, custom)
                    sess.rtc_ready = True

                    # Входящий звук регистрируется уже ПОСЛЕ connect_p2p, иначе
                    # on_frames молчит. Слот — microphone, не speaker.
                    try:
                        await rtc.set_stream_sources(
                            uid, ntgcalls.StreamMode.PLAYBACK, sess._external_media())
                    except Exception as ex:
                        print(f"[CallBridge] call {sess.call_id}: playback source "
                              f"failed: {ex}", flush=True)
                        raise
                    for step in ("unmute", "resume"):
                        try:
                            await getattr(rtc, step)(uid)
                        except Exception:
                            pass

                    # сначала дренируем отложенный сигналинг, потом открываем
                    # fast-path: иначе новый пакет мог уехать раньше отложенных
                    with sess.pending_lock:
                        queued = list(sess.pending_signaling)
                        sess.pending_signaling.clear()
                    for d in queued:
                        try:
                            await rtc.send_signaling_data(uid, d)
                        except ntgcalls.ConnectionNotFound:
                            break
                    sess.ready.set()
                    sess.start_outbound()
                    print(f"[CallBridge] call {sess.call_id}: P2P connected", flush=True)
                except Exception as ex:
                    print(f"[CallBridge] setup_call error for {uid}: {ex}", flush=True)
                    # сообщаем Java, что звонок не поднялся: она перезвонит/отклонит
                    sess.send_json({"event": "call_failed", "call_id": sess.call_id,
                                    "user_id": uid, "reason": str(ex)})

            _run_async(setup_call(), f"setup {user_id}")
            threading.Thread(target=session.check_silence, daemon=True).start()
            session.warm_connections()
            session.send_json({"status": "ok", "call_id": call_id})

        elif action == "group_offer":
            chat_id = int(req["chat_id"])
            video = bool(req.get("video", False))
            title = req.get("title", "") or ""
            previous = active_calls.pop(chat_id, None)
            if previous is not None:
                previous.close()
                _stop_rtc(previous)
            print(f"[CallBridge] Joining group call in chat {chat_id} "
                  f"(video={video})...", flush=True)
            session = CallSession(chat_id, chat_id, False, conn,
                                  is_group=True, group_title=title,
                                  around=req.get("around", "") or "")
            session.set_state(req.get("mood", "") or "", req.get("residue", "") or "",
                              req.get("around", "") or "")
            active_calls[chat_id] = session
            sessions_here.append(session)
            want_video = video and session.newest_gallery_image() is not None

            async def group_offer(uid=chat_id, sess=session, want=want_video):
                try:
                    # create_call отдаёт offer для Telegram, connect ждёт ответ.
                    payload = await rtc.create_call(uid)
                    await rtc.set_stream_sources(
                        uid, ntgcalls.StreamMode.CAPTURE, sess._capture_media(want))
                    if want and not sess.start_camera():
                        # ffmpeg не поднялся: в SDP уже была камера, убираем её,
                        # иначе собеседники ждут видео, которого не будет
                        want = False
                        try:
                            await rtc.set_stream_sources(
                                uid, ntgcalls.StreamMode.CAPTURE, sess._capture_media(False))
                        except Exception as ex:
                            print(f"[CallBridge] camera reset failed: {ex}", flush=True)
                    sess.send_json({"event": "group_offer", "chat_id": uid,
                                    "payload": payload, "video": want})
                except Exception as ex:
                    print(f"[CallBridge] group_offer error for {uid}: {ex}", flush=True)
                    sess.send_json({"event": "call_failed", "call_id": sess.call_id,
                                    "user_id": uid, "reason": str(ex)})

            _run_async(group_offer(), f"group-offer {chat_id}")
            threading.Thread(target=session.check_silence, daemon=True).start()

        elif action == "group_connect":
            chat_id = int(req["chat_id"])
            payload = req.get("payload", "")
            session = active_calls.get(chat_id)
            if session is None:
                print(f"[CallBridge] group_connect for unknown chat {chat_id}", flush=True)
                return

            async def group_connect(uid=chat_id, sess=session, p=payload):
                try:
                    await rtc.connect(uid, p, False)
                    try:
                        await rtc.set_stream_sources(
                            uid, ntgcalls.StreamMode.PLAYBACK, sess._external_media())
                    except Exception as ex:
                        print(f"[CallBridge] group playback source failed: {ex}", flush=True)
                        raise
                    for step in ("unmute", "resume"):
                        try:
                            await getattr(rtc, step)(uid)
                        except Exception:
                            pass
                    sess.rtc_ready = True
                    sess.ready.set()
                    sess.start_outbound()
                    print(f"[CallBridge] group call {uid}: connected", flush=True)
                    sess.send_json({"event": "group_joined", "chat_id": uid})
                except Exception as ex:
                    print(f"[CallBridge] group_connect error for {uid}: {ex}", flush=True)
                    sess.send_json({"event": "call_failed", "call_id": sess.call_id,
                                    "user_id": uid, "reason": str(ex)})

            _run_async(group_connect(), f"group-connect {chat_id}")

        elif action == "group_leave":
            chat_id = int(req["chat_id"])
            session = active_calls.pop(chat_id, None)
            if session is not None:
                session.close()
                _stop_rtc(session)
            try:
                conn.sendall(json.dumps({"status": "ok"}).encode("utf-8") + b"\n")
            except Exception:
                pass

        elif action == "signaling_data":
            user_id = req["user_id"]
            data = base64.b64decode(req["data"])
            session = active_calls.get(user_id)
            if session is None:
                print(f"[CallBridge] signaling for unknown call {user_id} ignored", flush=True)
                return
            # атомарность с flush'ем в setup_call: иначе пакет, отправленный
            # fast-path, мог уехать раньше уже отложенных и сломать порядок
            # handshake'а
            with session.pending_lock:
                if not session.ready.is_set():
                    # соединение ещё поднимается — придержим, потом отправим разом
                    if len(session.pending_signaling) < 256:
                        session.pending_signaling.append(data)
                    else:
                        print(f"[CallBridge] pending signaling overflow for {user_id}, dropping",
                              flush=True)
                    return

            async def send_sig(uid=user_id, d=data):
                await rtc.send_signaling_data(uid, d)

            _run_async(send_sig(), f"signaling {user_id}")

        elif action == "discard_call":
            user_id = req.get("user_id")
            session = active_calls.pop(user_id, None)
            if session is not None:
                session.close()
                _stop_rtc(session)
            try:
                conn.sendall(json.dumps({"status": "ok"}).encode('utf-8') + b"\n")
            except Exception:
                pass

    except Exception as e:
        print(f"[CallBridge] Error handling request: {e}", flush=True)
        try:
            conn.sendall(json.dumps({"status": "error", "message": str(e)}).encode('utf-8') + b"\n")
        except Exception:
            pass

def run_loop():
    loop.run_forever()

def _shutdown(*_):
    """
    Гасим сессии и выходим. rtc.stop на выходе не зовём: нативная библиотека
    при завершении процесса падает в дамп, а звонок Telegram всё равно сбросит.
    """
    print("[CallBridge] shutting down...", flush=True)
    for session in list(active_calls.values()):
        try:
            session.close()   # отправит расшифровку Java
        except Exception:
            pass
    time.sleep(0.3)
    sys.stdout.flush()
    os._exit(0)


def main():
    for sig in (signal.SIGINT, signal.SIGTERM):
        try:
            signal.signal(sig, _shutdown)
        except Exception:
            pass
    threading.Thread(target=run_loop, daemon=True).start()
    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind(("127.0.0.1", BRIDGE_PORT))
    server.listen(5)
    print(f"[CallBridge] Listening on 127.0.0.1:{BRIDGE_PORT}...", flush=True)
    while True:
        try:
            conn, addr = server.accept()
        except OSError as e:
            # EMFILE (утечка fd) или EBADF не должны ронять main-поток молча:
            # мост умирает, а Java остаётся без call_failed
            print(f"[bridge] accept failed: {e}", flush=True)
            time.sleep(0.5)
            continue
        threading.Thread(target=handle_client, args=(conn,), daemon=True).start()

if __name__ == "__main__":
    main()
