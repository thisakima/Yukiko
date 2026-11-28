import json
import pathlib
import sys
import threading
import time
import unittest
from unittest.mock import patch

ROOT = pathlib.Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT))
import call_bridge as bridge


class StreamingResponse:
    status_code = 200

    def __init__(self, chunks):
        self.chunks = chunks

    def __enter__(self):
        return self

    def __exit__(self, *args):
        pass

    def iter_lines(self, decode_unicode=False):
        for chunk in self.chunks:
            data = json.dumps({'choices': [{'delta': {'content': chunk}}]}, ensure_ascii=False)
            line = f'data: {data}'.encode('utf-8')
            yield line.decode('latin-1') if decode_unicode else line
        yield b'data: [DONE]'


class CallBridgeTests(unittest.TestCase):
    def session(self, group=False):
        with patch.object(bridge, 'build_system_prompt', return_value='test'):
            session = bridge.CallSession(1, 2, False, None, is_group=group)
        self.addCleanup(session.close)
        return session

    def test_group_can_choose_silence_without_synthesis(self):
        session = self.session(group=True)
        session.http.post = lambda *a, **kw: StreamingResponse(['[SIL', 'ENCE].'])
        with patch.object(session, 'synthesize') as synthesize:
            self.assertEqual('', session.respond('кто-то говорит'))
            time.sleep(0.25)
            synthesize.assert_not_called()
            self.assertEqual([], session.dialog_history)

    def test_outgoing_prompt_identifies_who_initiated_call(self):
        with patch.object(bridge, '_read_prompt', return_value=''), \
                patch.object(bridge, '_around_block', return_value=''), \
                patch.object(bridge, '_working_memory_block', return_value=''), \
                patch.object(bridge, '_journal_block', return_value=''):
            outgoing = bridge.build_system_prompt('Alex', is_outgoing=True)
            incoming = bridge.build_system_prompt('Alex', is_outgoing=False)
        self.assertIn('Ты позвонила Alex', outgoing)
        self.assertIn('Тебе позвонил(а) Alex', incoming)

    def test_call_prompt_keeps_her_rules_but_drops_the_tool_reference(self):
        prompts = {
            'system.md': '<instructions>\nBe yourself.\n</instructions>\n<tool_reference>\n# Tool reference\n- `#send_telegram_message` sends text.\n</tool_reference>',
            'character_base.md': 'My name is ${CHARACTER_NAME}.',
            'character_appearance.md': 'wine-red bob',
            'messages_epilogue.md': 'lowercase, short',
        }
        with patch.object(bridge, '_read_prompt', side_effect=lambda name: prompts.get(name, '')), \
                patch.object(bridge, '_around_block', return_value=''), \
                patch.object(bridge, '_working_memory_block', return_value=''), \
                patch.object(bridge, '_journal_block', return_value=''):
            prompt = bridge.build_system_prompt()
        self.assertIn('Be yourself.', prompt)
        self.assertIn('My name is ${CHARACTER_NAME}.', prompt)
        self.assertNotIn('send_telegram_message', prompt)
        self.assertNotIn('tool_reference', prompt)
        self.assertNotIn('developers', prompt)

    def test_streamed_reply_is_synthesized_once(self):
        session = self.session()
        session.http.post = lambda *a, **kw: StreamingResponse(['Версия 1.', '5 доступна.', ' Как дела?'])
        spoken = []
        session.synthesize = lambda text: spoken.append(text) or b'fake'
        session.enqueue_speech = lambda audio, generation: True
        self.assertEqual('Версия 1.5 доступна. Как дела?', session.respond('привет'))
        deadline = time.monotonic() + 2
        while len(spoken) < 2 and time.monotonic() < deadline:
            time.sleep(0.01)
        self.assertEqual(['Версия 1.5 доступна.', 'Как дела?'], spoken)
        self.assertEqual(2, len(session.dialog_history))

    def test_interruption_during_fallback_does_not_speak_stale_answer(self):
        session = self.session()
        started, finish = threading.Event(), threading.Event()
        session.generate_reply_streaming = lambda text: None

        def fallback(text):
            started.set()
            finish.wait(2)
            return 'устаревший ответ'

        session.generate_reply = fallback
        with patch.object(session, 'speak_reply') as speak:
            thread = threading.Thread(target=session.respond, args=('привет',))
            thread.start()
            self.assertTrue(started.wait(2))
            session.handle_caller_interruption()
            finish.set()
            thread.join(2)
            self.assertFalse(thread.is_alive())
            speak.assert_not_called()

    def test_new_speech_during_transcription_cancels_old_turn(self):
        session = self.session()
        started, finish = threading.Event(), threading.Event()

        def transcribe(audio):
            started.set()
            finish.wait(2)
            return 'старая реплика'

        session.transcribe = transcribe
        with patch.object(session, 'respond') as respond:
            thread = threading.Thread(target=session.process_utterance, args=(b'audio',))
            thread.start()
            self.assertTrue(started.wait(2))
            session.handle_caller_interruption()
            finish.set()
            thread.join(2)
            self.assertFalse(thread.is_alive())
            respond.assert_not_called()


if __name__ == '__main__':
    unittest.main()
