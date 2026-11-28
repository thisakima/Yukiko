package ru.rainedev.raine.browser;

import com.microsoft.playwright.Frame;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.ScreenshotScale;
import com.microsoft.playwright.options.ScreenshotType;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/** Captures a bounded, consecutive piece of the currently playing page, not the source file. */
final class BrowserWatch {
    record Shot(double position, byte[] jpeg) {}
    record Clip(List<Shot> shots, byte[] audio, String audioType, String status, double from, double to) {}

    private static final String START = """
            async () => {
              const candidates = [...document.querySelectorAll('video,audio')].filter(e => {
                const r = e.getBoundingClientRect();
                return (!e.paused || e.__rainePausedByWatch) && !e.ended && e.readyState >= 2 &&
                  (e.tagName === 'AUDIO' || (r.width > 0 && r.height > 0 && r.bottom > 0 && r.right > 0
                    && r.top < innerHeight && r.left < innerWidth));
              });
              // Prefer the large visible video over tiny autoplay previews or a hidden audio element.
              candidates.sort((a, b) => {
                const score = e => { const r = e.getBoundingClientRect();
                  return (e.paused ? 0 : 1e9) + (e.tagName === 'VIDEO' ? r.width * r.height : 0); };
                return score(b) - score(a);
              });
              const media = candidates[0];
              if (!media) return null;
              if (media.paused) {
                try { await media.play(); } catch (e) { return null; }
              }
              delete media.__rainePausedByWatch;
              const state = {media, from: media.currentTime, recorder: null, chunks: [], stream: null, error: '', audioContext: null, pcm: []};
              window.__raineWatch = state;
              try {
                const capture = media.captureStream || media.mozCaptureStream;
                if (!capture) throw Error('browser does not expose a media capture stream');
                const source = capture.call(media);
                const tracks = source.getAudioTracks();
                if (!tracks.length) throw Error('player exposed no audio track');
                state.stream = new MediaStream(tracks);
                // Capture decoded audio directly as PCM. WAV avoids gateway WebM MIME sniffing errors.
                const context = new AudioContext();
                const input = context.createMediaStreamSource(state.stream);
                const processor = context.createScriptProcessor(4096, 1, 1);
                const mute = context.createGain(); mute.gain.value = 0;
                state.audioContext = context; state.input = input; state.processor = processor; state.mute = mute;
                processor.onaudioprocess = e => state.pcm.push(new Float32Array(e.inputBuffer.getChannelData(0)));
                input.connect(processor); processor.connect(mute); mute.connect(context.destination);
                await context.resume();
                /* MediaRecorder remains a fallback if an engine does not produce PCM. */
                const types = ['audio/ogg;codecs=opus', 'audio/webm;codecs=opus', 'audio/ogg', 'audio/webm'];
                let failure = '';
                for (const type of types.filter(t => MediaRecorder.isTypeSupported(t))) {
                  try {
                    const recorder = new MediaRecorder(state.stream, {mimeType:type});
                    recorder.ondataavailable = e => { if (e.data.size) state.chunks.push(e.data); };
                    recorder.start();
                    state.recorder = recorder;
                    break;
                  } catch (e) { failure = String(e.message || e); }
                }
                if (!state.recorder && context.state !== 'running') throw Error(failure || 'audio capture could not start');
              } catch (e) { state.error = String(e.message || e); }
              return {from:state.from, error:state.error};
            }
            """;

    private static final String FINISH = """
            async () => {
              const s = window.__raineWatch;
              if (!s) return {error:'player disappeared', from:0, to:0};
              const to = s.media.currentTime;
              const ended = s.media.ended;
              // Stop at the observed position while the model processes the segment.
              if (!s.media.paused) { s.media.pause(); s.media.__rainePausedByWatch = true; }
              let data = '', type = '';
              try {
                if (s.processor) { s.processor.disconnect(); s.input.disconnect(); s.mute.disconnect(); }
                if (s.pcm.length) {
                  const length = s.pcm.reduce((n, p) => n + p.length, 0);
                  const bytes = new ArrayBuffer(44 + length * 2), v = new DataView(bytes);
                  const write = (offset, text) => { for (let i = 0; i < text.length; i++) v.setUint8(offset + i, text.charCodeAt(i)); };
                  write(0, 'RIFF'); v.setUint32(4, 36 + length * 2, true); write(8, 'WAVE'); write(12, 'fmt ');
                  v.setUint32(16, 16, true); v.setUint16(20, 1, true); v.setUint16(22, 1, true);
                  v.setUint32(24, s.audioContext.sampleRate, true); v.setUint32(28, s.audioContext.sampleRate * 2, true);
                  v.setUint16(32, 2, true); v.setUint16(34, 16, true); write(36, 'data'); v.setUint32(40, length * 2, true);
                  let offset = 44;
                  for (const chunk of s.pcm) for (const sample of chunk) {
                    const x = Math.max(-1, Math.min(1, sample)); v.setInt16(offset, x < 0 ? x * 32768 : x * 32767, true); offset += 2;
                  }
                  type = 'audio/wav';
                  data = await new Promise(resolve => {
                    const r = new FileReader(); r.onload = () => resolve(String(r.result).split(',')[1]);
                    r.onerror = () => resolve(''); r.readAsDataURL(new Blob([bytes], {type}));
                  });
                }
                if (s.recorder) {
                  if (s.recorder.state !== 'inactive') {
                    await new Promise(resolve => {
                      const timeout = setTimeout(resolve, 3000);
                      s.recorder.addEventListener('stop', () => { clearTimeout(timeout); resolve(); }, {once:true});
                      s.recorder.stop();
                    });
                  }
                  const blob = new Blob(s.chunks, {type:s.recorder.mimeType});
                  if (!data && blob.size) { type = s.recorder.mimeType; data = await new Promise(resolve => {
                    const r = new FileReader(); r.onload = () => resolve(String(r.result).split(',')[1]);
                    r.onerror = () => resolve(''); r.readAsDataURL(blob);
                  }); }
                }
              } catch (e) { s.error = String(e.message || e); }
              finally { if (s.audioContext) await s.audioContext.close(); if (s.stream) s.stream.getTracks().forEach(t => t.stop()); delete window.__raineWatch; }
              return {from:s.from, to, ended, data, type, error:s.error};
            }
            """;

    private static final String POSITION = "() => window.__raineWatch?.media.currentTime ?? 0";
    private static final ObjectMapper JSON = new ObjectMapper();

    private BrowserWatch() {}

    @SuppressWarnings("unchecked")
    static Clip capture(Page page, int seconds) {
        Frame selected = null;
        java.util.Map<String, Object> started = null;
        for (Frame frame : page.frames()) {
            try {
                Object result = frame.evaluate(START);
                if (result instanceof java.util.Map<?, ?> map) {
                    selected = frame;
                    started = (java.util.Map<String, Object>) map;
                    break;
                }
            } catch (RuntimeException ignored) { /* frame navigated or is inaccessible */ }
        }
        if (selected == null) return new Clip(List.of(), null, "", "No playing visible video or audio was found. Start playback first.", 0, 0);
        List<Shot> shots = new ArrayList<>();
        long start = System.nanoTime();
        try {
          for (int i = 0; i < seconds; i += 2) {
                try {
                    double position = number(selected.evaluate(POSITION));
                    byte[] image = page.screenshot(new Page.ScreenshotOptions().setScale(ScreenshotScale.CSS)
                            .setType(ScreenshotType.JPEG).setQuality(75).setTimeout(3000));
                    shots.add(new Shot(position, image));
                } catch (RuntimeException ignored) { /* audio can still be useful */ }
                long deadline = start + Math.min(seconds, i + 2) * 1_000_000_000L;
                long remaining = (deadline - System.nanoTime()) / 1_000_000;
                if (remaining > 0) page.waitForTimeout(remaining);
          }
        } catch (RuntimeException ignored) { /* still try to stop recording and return captured data */ }
        try {
            var result = JSON.valueToTree(selected.evaluate(FINISH));
            String encoded = result.path("data").asText("");
            byte[] audio = encoded.isBlank() ? null : Base64.getDecoder().decode(encoded);
            String type = result.path("type").asText("");
            String error = result.path("error").asText("");
            String status = result.path("ended").asBoolean() ? "Playback ended." : "Playback paused at the end of this segment; call browser_watch again to continue.";
            if (!error.isBlank()) status += " Audio capture unavailable: " + error + ".";
            else if (audio == null) status += " No audio was captured.";
            return new Clip(shots, audio, type, status, result.path("from").asDouble(), result.path("to").asDouble());
        } catch (RuntimeException e) {
            return new Clip(shots, null, "", "Player disappeared or capture failed; audio unavailable.", number(started.get("from")), 0);
        }
    }

    private static double number(Object value) {
        return value instanceof Number n ? n.doubleValue() : 0;
    }
}
