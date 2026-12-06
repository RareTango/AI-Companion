#!/usr/bin/env python3
"""Her custom voice: a small text-to-speech server with voice cloning, on your own computer.

The PC client starts this in its own Python environment. It loads Chatterbox (MIT license,
Resemble AI) once and then turns text into speech in the voice of a short sample recording:
    GET  /health  -> {"ok": true, "device": "cuda", "sample_rate": 24000}
    POST /tts     {"text", "voice": "<path to .wav or empty for the built-in voice>",
                   "exaggeration": 0.5, "cfg_weight": 0.5, "temperature": 0.8} -> audio/wav
It listens on 127.0.0.1 only and every request needs the token it was started with.

Lines for the client: PHASE <text>, READY <port> <device>, ERROR <text>.
Only clone a voice you have the right to use: your own, or one whose owner agreed.
"""
import argparse
import copy
import io
import json
import os
import re
import shutil
import subprocess
import sys
import threading
import wave
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer


def say(kind, text):
    print(f"{kind} {text}", flush=True)


def has_nvidia():
    exe = shutil.which("nvidia-smi")
    if not exe:
        return False
    try:
        return subprocess.run([exe, "-L"], capture_output=True, timeout=20).returncode == 0
    except Exception:
        return False


def fix_cuda():
    """On Windows, PyPI's PyTorch is CPU-only: swap in the CUDA build of the same version."""
    import torch
    if torch.cuda.is_available() or not has_nvidia():
        print(f"PyTorch {torch.__version__}, CUDA available: {torch.cuda.is_available()}", flush=True)
        return
    version = torch.__version__.split("+")[0]
    for cu in ("cu126", "cu124", "cu118"):
        say("PHASE", f"Installing the graphics-card build of PyTorch ({cu})")
        r = subprocess.run([sys.executable, "-m", "pip", "install", f"torch=={version}", f"torchaudio=={version}",
                            "--index-url", f"https://download.pytorch.org/whl/{cu}", "--force-reinstall", "--no-deps"])
        if r.returncode == 0:
            return
    print("Couldn't get the CUDA build of PyTorch; the voice will run on the CPU (slower).", flush=True)


def pick_device(pref):
    import torch
    if pref != "auto":
        return pref
    if torch.cuda.is_available():
        return "cuda"
    if getattr(torch.backends, "mps", None) and torch.backends.mps.is_available():
        return "mps"
    return "cpu"


def split_text(text, limit=280):
    """Chatterbox speaks up to ~40 s at a time: long replies are said sentence by sentence."""
    text = re.sub(r"\s+", " ", text).strip()
    sentences = re.split(r"(?<=[.!?…])\s+", text)
    chunks, cur = [], ""
    for s in sentences:
        while len(s) > limit:  # one very long sentence: cut at a comma or space
            cut = max(s.rfind(",", 0, limit), s.rfind(" ", 0, limit))
            cut = cut if cut > limit // 3 else limit
            chunks.append(s[:cut + 1].strip())
            s = s[cut + 1:].strip()
        if cur and len(cur) + len(s) + 1 > limit:
            chunks.append(cur)
            cur = s
        else:
            cur = (cur + " " + s).strip()
    if cur:
        chunks.append(cur)
    return [c for c in chunks if re.search(r"\w", c)]


def to_wav(samples, sr):
    import numpy as np
    pcm = (np.clip(samples, -1.0, 1.0) * 32767).astype("<i2")
    buf = io.BytesIO()
    with wave.open(buf, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(sr)
        w.writeframes(pcm.tobytes())
    return buf.getvalue()


class Engine:
    def __init__(self, device):
        say("PHASE", "Loading the voice model (the first time downloads about 3 GB)")
        from chatterbox.tts import ChatterboxTTS
        try:
            self.model = ChatterboxTTS.from_pretrained(device=device)
        except Exception as e:
            if device == "cpu":
                raise
            print(f"Couldn't use {device} ({e}); using the CPU.", flush=True)
            device = "cpu"
            self.model = ChatterboxTTS.from_pretrained(device=device)
        self.device = device
        self.sr = self.model.sr
        self.builtin = copy.deepcopy(self.model.conds)
        self.voice = ""
        self.lock = threading.Lock()

    def synth(self, text, voice="", exaggeration=0.5, cfg_weight=0.5, temperature=0.8):
        import numpy as np
        import torch
        exaggeration = float(min(max(exaggeration, 0.25), 1.5))
        with self.lock:
            if voice != self.voice:
                if voice:
                    if not os.path.isfile(voice):
                        raise FileNotFoundError(f"Voice sample not found: {voice}")
                    self.model.prepare_conditionals(voice, exaggeration=exaggeration)
                else:
                    self.model.conds = copy.deepcopy(self.builtin)
                self.voice = voice
            parts = []
            gap = np.zeros(int(self.sr * 0.18), dtype=np.float32)
            for chunk in split_text(text):
                with torch.inference_mode():
                    wav = self.model.generate(chunk, exaggeration=exaggeration, cfg_weight=cfg_weight, temperature=temperature)
                parts += [wav.squeeze(0).detach().float().cpu().numpy(), gap]
            if not parts:
                return to_wav(np.zeros(int(self.sr * 0.2), dtype=np.float32), self.sr)
            return to_wav(np.concatenate(parts[:-1]), self.sr)


def serve(engine, port, token):
    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *a):
            pass

        def reply(self, code, ctype, body):
            self.send_response(code)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def error(self, code, msg):
            self.reply(code, "application/json", json.dumps({"error": msg}).encode())

        def authorized(self):
            if self.headers.get("X-Voice-Token") != token:
                self.error(401, "Wrong token")
                return False
            return True

        def do_GET(self):
            if not self.authorized():
                return
            if self.path == "/health":
                self.reply(200, "application/json", json.dumps({"ok": True, "device": engine.device, "sample_rate": engine.sr}).encode())
            else:
                self.error(404, "Not found")

        def do_POST(self):
            if not self.authorized():
                return
            if self.path != "/tts":
                return self.error(404, "Not found")
            try:
                req = json.loads(self.rfile.read(int(self.headers.get("Content-Length", 0))) or b"{}")
                text = str(req.get("text", "")).strip()[:4000]
                if not text:
                    return self.error(400, "No text")
                wav = engine.synth(text, req.get("voice", ""), req.get("exaggeration", 0.5),
                                   req.get("cfg_weight", 0.5), req.get("temperature", 0.8))
                self.reply(200, "audio/wav", wav)
            except FileNotFoundError as e:
                self.error(404, str(e))
            except Exception as e:
                print(f"TTS failed: {type(e).__name__}: {e}", flush=True)
                self.error(500, f"{type(e).__name__}: {e}")

    httpd = ThreadingHTTPServer(("127.0.0.1", port), Handler)
    say("READY", f"{httpd.server_address[1]} {engine.device}")
    httpd.serve_forever()


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--port", type=int, default=0)
    ap.add_argument("--device", default="auto", help="auto, cuda, mps or cpu")
    ap.add_argument("--token", default=os.environ.get("VOICE_TOKEN", ""))
    ap.add_argument("--fix-cuda", action="store_true", help="install the CUDA build of PyTorch if needed, then exit")
    ap.add_argument("--say", help="speak this text to --out and exit (a quick test)")
    ap.add_argument("--voice", default="", help="sample .wav for --say")
    ap.add_argument("--out", default="test.wav")
    args = ap.parse_args()

    if args.fix_cuda:
        fix_cuda()
        return
    engine = Engine(pick_device(args.device))
    if args.say:
        with open(args.out, "wb") as f:
            f.write(engine.synth(args.say, args.voice))
        print(f"Wrote {args.out}", flush=True)
        return
    if not args.token:
        say("ERROR", "Start it with --token (the PC client does this for you).")
        sys.exit(2)
    serve(engine, args.port, args.token)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        pass
    except Exception as e:
        import traceback
        traceback.print_exc()
        say("ERROR", f"{type(e).__name__}: {e}")
        sys.exit(1)
