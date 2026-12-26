"""离线引擎模块：ASR = Paraformer zh small int8 + Qwen3-ASR-0.6B int8；
TTS = MeloTTS（主）+ Suxin-Light（备用）+ MOSS-TTS-Nano（克隆）+ Edge-TTS（兜底）。

设计要点
--------
* 每个引擎独立成一个类，统一接口见 `BaseEngine`（load/unload/busy）。
* 2026-12-25 v0.3 架构：
    - ASR 主：Paraformer zh small int8（sherpa-onnx，~200MB，RTF 0.02）
    - ASR 高质量：Qwen3-ASR-0.6B int8 ONNX（sherpa-onnx，~1.6G，RTF 0.45，带标点）
    - TTS 主：MeloTTS zh_en（44.1k，RTF 0.55）
    - TTS 备用：Suxin-Light int8（22.05k，RTF 0.044，原生流式）
    - TTS 克隆：MOSS-TTS-Nano（按需加载，用完即卸，避免内存累积）
    - 兜底：Edge-TTS（云端）
* 线程数由 OMP_NUM_THREADS 控制（默认 8）。
"""
from __future__ import annotations

import asyncio
import io
import os
import re
import sys
import time
import threading
from dataclasses import dataclass, field
from typing import Any, Dict, List, Optional

import numpy as np

# 模型目录（`/opt/r1-speech/models` 只读挂载到 /models）
MODEL_DIR = os.environ.get("R1_MODEL_DIR", "/models")
DATA_DIR = os.environ.get("R1_DATA_DIR", "/data")
VOICES_DIR = os.path.join(DATA_DIR, "voices")

# 线程设置：实测 4~8 线程最优，16 线程反而变慢（见报告）。
THREADS = int(os.environ.get("OMP_NUM_THREADS", "8"))

# 线程安全串行锁：单容器、单 worker 下同一时刻只允许一个引擎推理。
_INFER_LOCK = threading.Lock()

# 新模型（2026-12-25 挖掘）目录
NEW_MODELS = os.path.join(MODEL_DIR, "_cand", "new")
PARAFORMER_DIR = os.path.join(NEW_MODELS, "sherpa-onnx-paraformer-zh-small-2024-03-09")
QWEN3_ASR_DIR = os.path.join(NEW_MODELS, "sherpa-onnx-qwen3-asr-0.6B-int8-2026-03-25")
SUXIN_DIR = os.path.join(NEW_MODELS, "suxin-light")

VOICE_NAME_RE = re.compile(r"^[A-Za-z0-9_-]{1,32}$")

# ---- 多音色 TTS 引擎的音色元数据（2026-12-25 v0.3.1：支持配置默认音色）----
# MOSS：18 个内置音色 + 用户克隆（clone:<name>）
MOSS_DEFAULT_VOICE = "Xiaoyu"
# MOSS 常驻模式下的进程 RSS 保护阈值（MB）：超过则强制释放 runtime（<=0 关闭该保护）
MOSS_RSS_LIMIT_MB = float(os.environ.get("R1_MOSS_RSS_LIMIT_MB", "6500"))
# Edge-TTS：常用中文 *Neural 音色（仅用于 Web 下拉展示；API 可传任意 *Neural 音色）
EDGE_DEFAULT_VOICE = "zh-CN-XiaoxiaoNeural"
EDGE_VOICES = [
    ("zh-CN-XiaoxiaoNeural", "晓晓 · 女（默认）"),
    ("zh-CN-XiaoyiNeural", "晓伊 · 女"),
    ("zh-CN-YunjianNeural", "云健 · 男（解说）"),
    ("zh-CN-YunxiNeural", "云希 · 男（活泼）"),
    ("zh-CN-YunyangNeural", "云扬 · 男（新闻）"),
    ("zh-CN-YunxiaNeural", "云夏 · 男童"),
    ("zh-CN-liaoning-XiaobeiNeural", "晓北 · 女（东北）"),
    ("zh-CN-shaanxi-XiaoniNeural", "晓妮 · 女（陕西）"),
    ("zh-HK-HiuGaaiNeural", "晓佳 · 粤语女"),
    ("zh-HK-WanLungNeural", "云龙 · 粤语男"),
    ("zh-TW-HsiaoChenNeural", "晓臻 · 台湾女"),
]
EDGE_VOICE_RE = re.compile(r"^[a-z]{2,3}(-[A-Za-z0-9]+)+Neural$")


def moss_builtin_voices() -> List[str]:
    """从 MOSS manifest 读取内置音色名。"""
    p = os.path.join(MODEL_DIR, "_cand", "moss-onnx", "tts", "browser_poc_manifest.json")
    try:
        import json
        with open(p, "r", encoding="utf-8") as f:
            d = json.load(f)
        return [str(v.get("voice")) for v in d.get("builtin_voices", []) if v.get("voice")]
    except Exception:
        return []


# 各 TTS 引擎输出采样率（/tts/stream 头 X-Sample-Rate 与 mp3 转码用；与引擎实际输出一致）
TTS_SAMPLE_RATE = {"melo": 44100, "suxin": 22050, "moss": 48000, "edge": 24000}


def proc_rss_mb() -> float:
    """当前进程 RSS（MB），读 /proc/self/status VmRSS。"""
    try:
        with open("/proc/self/status", "r") as f:
            for line in f:
                if line.startswith("VmRSS:"):
                    return int(line.split()[1]) / 1024.0
    except Exception:
        pass
    return 0.0



def wav_to_float_mono16k(wav_bytes: bytes):
    """把任意 wav bytes 转成 16k 单声道 float32 数组 + 采样率。"""
    import soundfile as sf

    data, sr = sf.read(io.BytesIO(wav_bytes), dtype="float32", always_2d=False)
    if data.ndim > 1:
        data = data.mean(axis=1)
    if sr != 16000:
        n = int(round(len(data) * 16000 / sr))
        if n > 0:
            idx = np.linspace(0, len(data) - 1, n)
            data = np.interp(idx, np.arange(len(data)), data).astype("float32")
    return data, 16000


# ---- 流式输出辅助（v0.4.0：/tts/stream 输出 16bit 单声道 PCM）----
def f32_to_s16le(a) -> bytes:
    """float32 [-1,1] → signed 16bit little-endian PCM bytes。"""
    x = np.asarray(a, dtype="float32").reshape(-1)
    if not len(x):
        return b""
    x = np.clip(x, -1.0, 1.0)
    return (x * 32767.0).astype("<i2").tobytes()


def wav_to_pcm(wav_bytes: bytes):
    """整段 WAV → (pcm_s16le bytes, sample_rate)。"""
    import soundfile as sf

    data, sr = sf.read(io.BytesIO(wav_bytes), dtype="float32", always_2d=False)
    if data.ndim > 1:
        data = data.mean(axis=1)
    return f32_to_s16le(data), int(sr)


_STREAM_BREAK = re.compile(r"(?<=[。！？!?；;…\n])|(?<=[，,、：:])")


def split_for_stream(text: str, max_chars: int = 24) -> List[str]:
    """把文本按标点切成较短分句（供无原生流式的引擎做「分句流式」）。

    按标点切分后贪心合并，每段不超过 max_chars（单句过长时硬切）。首段尽量短以降低首包延迟。
    """
    text = (text or "").strip()
    if not text:
        return []
    parts = [p for p in _STREAM_BREAK.split(text) if p and p.strip()]
    chunks: List[str] = []
    cur = ""
    for p in parts:
        # 超长无标点片段 → 硬切
        while len(p) > max_chars:
            take = max_chars - len(cur)
            if take < max_chars // 2:
                if cur:
                    chunks.append(cur)
                cur = ""
                take = max_chars
            cur += p[:take]
            p = p[take:]
            chunks.append(cur)
            cur = ""
        if not p:
            continue
        if cur and len(cur) + len(p) > max_chars:
            chunks.append(cur)
            cur = p
        else:
            cur += p
    if cur:
        chunks.append(cur)
    return [c for c in chunks if c.strip()]


@dataclass
class BaseEngine:
    name: str = ""
    kind: str = ""          # "asr" | "tts"
    size_mb: int = 0        # 权重磁盘大小（仅文档/日志用）
    mem_est_g: float = 0.0  # 常驻内存估算（GB）
    loaded: bool = False
    last_used: float = 0.0
    idle_s: float = 0.0
    error: str = ""
    ready_at: float = 0.0
    _impl: Any = field(default=None, repr=False)

    # ---- 生命周期 ----
    def load(self):
        raise NotImplementedError

    def unload(self):
        raise NotImplementedError

    def touch(self):
        self.last_used = time.time()

    @property
    def busy(self) -> bool:
        return self.loaded and (time.time() - self.last_used) < self.idle_s

    # ---- 能力 ----
    def supports_async(self) -> bool:
        return True

    # ---- 流式合成（v0.4.0）----
    def stream_synthesize(self, text: str, voice: str = ""):
        """逐块产出 (pcm_s16le_bytes, sample_rate)。

        默认实现（无原生流式的引擎）：整段合成后作为单块产出，延迟等同非流式。
        子类可 override 做真正的分块/分句流式。
        """
        wav = self.synthesize(text, voice)
        pcm, sr = wav_to_pcm(wav)
        if pcm:
            yield pcm, sr


# ==========================================================================
# 1) Paraformer zh small int8（sherpa-onnx）—— ASR 主引擎
#    RTF 0.020，RSS ~200MB，纯中文、无标点（实测 2026-12-25）
# ==========================================================================
class ParaformerAsrEngine(BaseEngine):
    def __init__(self):
        super().__init__(name="paraformer", kind="asr", size_mb=78, mem_est_g=0.20)
        self._rec = None

    def load(self):
        if self.loaded:
            return
        import sherpa_onnx as so  # type: ignore

        self._rec = so.OfflineRecognizer.from_paraformer(
            paraformer=os.path.join(PARAFORMER_DIR, "model.int8.onnx"),
            tokens=os.path.join(PARAFORMER_DIR, "tokens.txt"),
            num_threads=THREADS,
            provider="cpu",
            debug=False,
        )
        self.loaded = True
        self.ready_at = time.time()
        self.error = ""

    def unload(self):
        self._rec = None
        self.loaded = False
        self.error = ""
        try:
            import gc
            gc.collect()
        except Exception:
            pass

    def transcribe(self, wav_bytes: bytes) -> Dict[str, Any]:
        if not self.loaded:
            self.load()
        data, sr = wav_to_float_mono16k(wav_bytes)
        with _INFER_LOCK:
            s = self._rec.create_stream()
            s.accept_waveform(sr, data.tolist())
            self._rec.decode_stream(s)
            txt = (s.result.text or "").strip()
        self.touch()
        return {"text": txt, "engine": self.name, "conf": 1.0, "emotion": "neutral"}


# ==========================================================================
# 2) Qwen3-ASR-0.6B int8 ONNX（sherpa-onnx）—— ASR 高质量档
#    RTF 0.448，RSS ~1.6G，30 语言 + 方言，输出带标点（实测 2026-12-25）
# ==========================================================================
class Qwen3AsrEngine(BaseEngine):
    def __init__(self):
        super().__init__(name="qwen3", kind="asr", size_mb=959, mem_est_g=1.63)
        self._rec = None

    def load(self):
        if self.loaded:
            return
        import sherpa_onnx as so  # type: ignore

        self._rec = so.OfflineRecognizer.from_qwen3_asr(
            conv_frontend=os.path.join(QWEN3_ASR_DIR, "conv_frontend.onnx"),
            encoder=os.path.join(QWEN3_ASR_DIR, "encoder.int8.onnx"),
            decoder=os.path.join(QWEN3_ASR_DIR, "decoder.int8.onnx"),
            tokenizer=os.path.join(QWEN3_ASR_DIR, "tokenizer"),
            num_threads=THREADS,
            provider="cpu",
            debug=False,
        )
        self.loaded = True
        self.ready_at = time.time()
        self.error = ""

    def unload(self):
        self._rec = None
        self.loaded = False
        self.error = ""
        try:
            import gc
            gc.collect()
        except Exception:
            pass

    def transcribe(self, wav_bytes: bytes) -> Dict[str, Any]:
        if not self.loaded:
            self.load()
        data, sr = wav_to_float_mono16k(wav_bytes)
        with _INFER_LOCK:
            s = self._rec.create_stream()
            s.accept_waveform(sr, data.tolist())
            self._rec.decode_stream(s)
            txt = (s.result.text or "").strip()
        self.touch()
        return {"text": txt, "engine": self.name, "conf": 1.0, "emotion": "neutral"}


# ==========================================================================
# 3) MeloTTS zh_en（sherpa-onnx，44.1k）—— TTS 主引擎
# ==========================================================================
class MeloTtsEngine(BaseEngine):
    def __init__(self):
        super().__init__(name="melo", kind="tts", size_mb=170, mem_est_g=0.45)
        self._tts = None

    def load(self):
        if self.loaded:
            return
        import sherpa_onnx as so  # type: ignore

        mdir = os.path.join(MODEL_DIR, "_cand", "vits-melo-tts-zh_en")

        def fsts(names):
            return ",".join(os.path.join(mdir, n) for n in names)

        cfg = so.OfflineTtsConfig(
            model=so.OfflineTtsModelConfig(
                vits=so.OfflineTtsVitsModelConfig(
                    model=os.path.join(mdir, "model.onnx"),
                    lexicon=os.path.join(mdir, "lexicon.txt"),
                    tokens=os.path.join(mdir, "tokens.txt"),
                    dict_dir=os.path.join(mdir, "dict"),
                ),
                provider="cpu",
                num_threads=THREADS,
            ),
            rule_fsts=fsts(["date.fst", "number.fst", "phone.fst", "new_heteronym.fst"]),
        )
        self._tts = so.OfflineTts(cfg)
        self.loaded = True
        self.ready_at = time.time()
        self.error = ""

    def unload(self):
        self._tts = None
        self.loaded = False
        self.error = ""
        try:
            import gc
            gc.collect()
        except Exception:
            pass

    def synthesize(self, text: str, voice: str = "") -> bytes:
        if not self.loaded:
            self.load()
        import soundfile as sf

        with _INFER_LOCK:
            a = self._tts.generate(text, sid=0, speed=1.0)
            audio = np.asarray(a.samples, dtype="float32")
            sr = int(a.sample_rate)
        buf = io.BytesIO()
        sf.write(buf, audio, sr, format="WAV", subtype="PCM_16")
        self.touch()
        return buf.getvalue()

    def synthesize_pcm(self, text: str, voice: str = ""):
        """直接产出 (pcm_s16le_bytes, sample_rate)，省去 WAV 编解码往返。"""
        if not self.loaded:
            self.load()
        with _INFER_LOCK:
            a = self._tts.generate(text, sid=0, speed=1.0)
            audio = np.asarray(a.samples, dtype="float32")
            sr = int(a.sample_rate)
        self.touch()
        return f32_to_s16le(audio), sr

    def stream_synthesize(self, text: str, voice: str = ""):
        """分句流式：按标点切成 ≤24 字的短句，逐句合成并直接吐 PCM。

        首包延迟 ≈ 第一短句的合成时间（整段 ≈8s → 首句 ≈1.5s 级）。
        """
        if not self.loaded:
            self.load()
        for seg in split_for_stream(text):
            pcm, sr = self.synthesize_pcm(seg, voice)
            if pcm:
                yield pcm, sr


# ==========================================================================
# 4) Suxin-Light int8（苏心 TTS，2026-12）—— TTS 备用引擎
#    67MB / 230MB / RTF 0.044 / 原生流式 / 中英混读 / MIT
# ==========================================================================
class SuxinTtsEngine(BaseEngine):
    def __init__(self):
        super().__init__(name="suxin", kind="tts", size_mb=67, mem_est_g=0.23)
        self._tts = None

    def load(self):
        if self.loaded:
            return
        if SUXIN_DIR not in sys.path:
            sys.path.insert(0, SUXIN_DIR)
        from suxin_tts.synthesizer import SuxinTTS, SuxinTTSConfig  # type: ignore

        self._tts = SuxinTTS(
            SuxinTTSConfig(
                model_dir=SUXIN_DIR,
                model_file="zh_en-suxin-light.int8-excldec.onnx",
                intra_op_num_threads=THREADS,
                inter_op_num_threads=1,
            )
        )
        self._tts.load()
        self.loaded = True
        self.ready_at = time.time()
        self.error = ""

    def unload(self):
        try:
            if self._tts is not None:
                self._tts.close()
        except Exception:
            pass
        self._tts = None
        self.loaded = False
        self.error = ""
        try:
            import gc
            gc.collect()
        except Exception:
            pass

    def synthesize(self, text: str, voice: str = "") -> bytes:
        if not self.loaded:
            self.load()
        import soundfile as sf

        with _INFER_LOCK:
            audio = self._tts.synthesize_long(text)
            sr = int(self._tts.sample_rate)
        audio = np.asarray(audio, dtype="float32").reshape(-1)
        buf = io.BytesIO()
        sf.write(buf, audio, sr, format="WAV", subtype="PCM_16")
        self.touch()
        return buf.getvalue()

    def stream_synthesize(self, text: str, voice: str = ""):
        """原生流式：透传 Suxin 的 async synthesize_stream，每个产出块立即转 PCM 吐出。"""
        if not self.loaded:
            self.load()
        import queue

        q: "queue.Queue" = queue.Queue(maxsize=16)
        stop = threading.Event()
        err_box: List[BaseException] = []

        def _put(item) -> None:
            while not stop.is_set():
                try:
                    q.put(item, timeout=0.2)
                    return
                except queue.Full:
                    continue

        def _worker():
            async def _run():
                async for a in self._tts.synthesize_stream(text):
                    if stop.is_set():
                        break
                    _put(("chunk", np.asarray(a, dtype="float32").reshape(-1)))

            try:
                asyncio.run(_run())
                _put(("done", None))
            except Exception as ex:  # pragma: no cover
                err_box.append(ex)
                _put(("err", ex))

        worker: Optional[threading.Thread] = None
        _INFER_LOCK.acquire()
        try:
            worker = threading.Thread(target=_worker, name="suxin-stream", daemon=True)
            worker.start()
            sr = int(self._tts.sample_rate)
            got = False
            while True:
                try:
                    kind, val = q.get(timeout=30.0)
                except queue.Empty:
                    raise TimeoutError("suxin stream timed out")
                if kind == "done":
                    break
                if kind == "err":
                    raise val
                pcm = f32_to_s16le(val)
                if not pcm:
                    continue
                got = True
                self.touch()
                yield pcm, sr
            if not got and err_box:
                raise err_box[0]
            if not got:
                self.touch()
        finally:
            stop.set()
            # 必须等 worker 退出后再释放 _INFER_LOCK，防止并发访问同一 ONNX session
            if worker is not None and worker.is_alive():
                worker.join(timeout=5.0)
            try:
                _INFER_LOCK.release()
            except RuntimeError:
                pass


# ==========================================================================
# 5) MOSS-TTS-Nano ONNX —— 零样本克隆 + 18 内置音色
#    按需加载 → 合成 → 立刻卸载（内存只增不减，实测 7.3G → OOM）
#    voice 支持：内置名（Junhao/Xiaoyu/...）或 "clone:<name>"（/data/voices/<name>.wav）
# ==========================================================================
_LIBC_MALLOC_TRIM = None


def _trim_heap() -> None:
    global _LIBC_MALLOC_TRIM
    try:
        import gc
        gc.collect()
        if _LIBC_MALLOC_TRIM is None:
            import ctypes
            _LIBC_MALLOC_TRIM = ctypes.CDLL("libc.so.6").malloc_trim
        _LIBC_MALLOC_TRIM(0)
    except Exception:
        pass


class MossTtsEngine(BaseEngine):
    def __init__(self):
        super().__init__(name="moss", kind="tts", size_mb=728, mem_est_g=2.10)
        self._rt = None
        self._num_threads = max(2, min(THREADS, 4))
        # v0.4.0：内存足够时保持常驻（免去每次 5–7s 加载）；超 RSS 阈值或空闲超时则释放
        self.keep_loaded = True

    @staticmethod
    def _import_runtime():
        src = os.path.join(MODEL_DIR, "_cand", "moss-onnx", "src")
        if src not in sys.path:
            sys.path.insert(0, src)
        from onnx_tts_runtime import OnnxTtsRuntime  # type: ignore
        return OnnxTtsRuntime

    def load(self):
        if self.loaded:
            return
        OnnxTtsRuntime = self._import_runtime()
        mdir = os.path.join(MODEL_DIR, "_cand", "moss-onnx")
        self._rt = OnnxTtsRuntime(
            model_dir=mdir,
            thread_count=self._num_threads,
            output_dir="/tmp/moss_tts_out",
            execution_provider="cpu",
        )
        self.loaded = True
        self.ready_at = time.time()
        self.error = ""

    def unload(self):
        self._rt = None
        self.loaded = False
        self.error = ""
        try:
            import gc
            gc.collect()
        except Exception:
            pass

    def _release_after_use(self) -> None:
        """合成完成后释放 MOSS runtime 并归还堆内存给系统。"""
        self._rt = None
        self.loaded = False
        _trim_heap()

    def _resolve_voice(self, voice: str):
        voice = (voice or "").strip()
        if voice.startswith("clone:"):
            cname = voice.split(":", 1)[1].strip()
            if not VOICE_NAME_RE.match(cname):
                raise ValueError(f"invalid clone voice name: {cname}")
            prompt_audio = os.path.join(VOICES_DIR, cname + ".wav")
            if not os.path.exists(prompt_audio):
                raise FileNotFoundError(f"clone voice not found: {cname}")
            return "Junhao", prompt_audio  # 占位（prompt_audio_path 优先）
        return (voice or MOSS_DEFAULT_VOICE), None

    @staticmethod
    def _chunk_frame_budget(seg: str) -> int:
        # 帧数预算：12.5 帧/秒（0.08s/帧），中文约 0.26s/字，单句上限 [48, 180]（≈14.4s/句）
        n = len(seg or "")
        est_seconds = max(0.8, n * 0.26 + 0.6)
        return int(min(180, max(48, est_seconds * 12.5 * 1.35 + 24)))

    def _finish_use(self) -> None:
        self.touch()
        # v0.4.0：常驻模式（keep_loaded）→ 保留 runtime 以免每次重载 5–7s；
        # 但 MOSS 连续合成存在内存增长风险，RSS 超阈值（默认 6.5G）或配置关闭时仍立刻释放。
        rss = proc_rss_mb()
        if self.keep_loaded and (MOSS_RSS_LIMIT_MB <= 0 or rss < MOSS_RSS_LIMIT_MB):
            _trim_heap()
        else:
            self._release_after_use()

    def _iter_chunk_waveforms(self, text: str, voice: str = ""):
        """方案 A：外层按标点分句（≤28 字）+ 逐句独立帧预算 + sample_mode='fixed'。

        彻底解除整段 16s（200 帧）限制，同时避免单句不吐 EOS 时打满超大帧预算卡死 CPU；
        直接调 synthesize_single_chunk 省去 /tmp/moss_tts_out/last.wav 磁盘 I/O。
        """
        if not self.loaded:
            self.load()
        use_voice, prompt_audio = self._resolve_voice(voice)
        try:
            with _INFER_LOCK:
                prepared = self._rt.prepare_synthesis_text(
                    text=text,
                    voice=use_voice,
                    enable_wetext=False,
                    enable_normalize_tts_text=True,
                )
                prepared_text = str(prepared["text"] or "").strip() or (text or "").strip()
                prompt_audio_codes = self._rt.resolve_prompt_audio_codes(
                    voice=use_voice, prompt_audio_path=prompt_audio
                )
                sr = int(self._rt.codec_meta["codec_config"]["sample_rate"])
            segs = [s for s in split_for_stream(prepared_text, max_chars=28) if s.strip()]
            if not segs:
                segs = [prepared_text]
            pause_samples = int(round(sr * 0.18))
            for idx, seg in enumerate(segs):
                frames = self._chunk_frame_budget(seg)
                with _INFER_LOCK:
                    gd = self._rt.manifest["generation_defaults"]
                    gd["max_new_frames"] = frames
                    gd["sample_mode"] = "fixed"
                    gd["do_sample"] = True
                    r = self._rt.synthesize_single_chunk(
                        text=seg,
                        prompt_audio_codes=prompt_audio_codes,
                        streaming=False,
                    )
                    w = np.asarray(r["waveform"], dtype="float32")
                if w.ndim > 1:
                    w = w.mean(axis=1)
                yield w, sr, (pause_samples if idx < len(segs) - 1 else 0)
        finally:
            self._finish_use()

    def synthesize(self, text: str, voice: str = "") -> bytes:
        import soundfile as sf

        parts: List[np.ndarray] = []
        sr = 24000
        for w, cur_sr, pause_samples in self._iter_chunk_waveforms(text, voice):
            sr = cur_sr
            if w.size > 0:
                parts.append(w)
            if pause_samples > 0:
                parts.append(np.zeros((pause_samples,), dtype="float32"))
        full_w = np.concatenate(parts) if parts else np.zeros((0,), dtype="float32")
        buf = io.BytesIO()
        sf.write(buf, full_w, sr, format="WAV", subtype="PCM_16")
        return buf.getvalue()

    def stream_synthesize(self, text: str, voice: str = ""):
        """逐句流式输出 PCM（每句独立帧预算，解除 16s 上限）。"""
        for w, sr, pause_samples in self._iter_chunk_waveforms(text, voice):
            if w.size > 0:
                yield f32_to_s16le(w), sr
            if pause_samples > 0:
                yield bytes(pause_samples * 2), sr


# ==========================================================================
# 6) Edge-TTS（云端兜底，无权重）
# ==========================================================================
class EdgeTtsEngine(BaseEngine):
    def __init__(self):
        super().__init__(name="edge", kind="tts", size_mb=0, mem_est_g=0.05)
        self.loaded = True
        self.ready_at = time.time()

    def load(self):
        self.loaded = True

    def unload(self):
        # 无权重可释放
        pass

    def synthesize(self, text: str, voice: str = "") -> bytes:
        """Edge-TTS 云端兜底。在独立线程跑一个全新的事件循环，最稳。"""
        import asyncio
        import edge_tts  # type: ignore

        async def _run():
            buf = bytearray()
            com = edge_tts.Communicate(text, voice or EDGE_DEFAULT_VOICE)
            async for chunk in com.stream():
                if chunk["type"] == "audio":
                    buf += chunk["data"]
            return bytes(buf)

        try:
            loop = asyncio.get_running_loop()
        except RuntimeError:
            loop = None

        if loop is not None:
            from concurrent.futures import ThreadPoolExecutor
            with ThreadPoolExecutor(max_workers=1) as ex:
                data = ex.submit(lambda: asyncio.run(_run())).result(timeout=60)
        else:
            data = asyncio.run(_run())
        self.touch()
        # Edge-TTS 返回 MP3；统一转成 WAV（先落临时文件再读，避免 pipe 输出 header 长度字段异常）。
        return self._mp3_to_wav(data)

    @staticmethod
    def _mp3_to_wav(mp3: bytes) -> bytes:
        if not mp3:
            return mp3
        if mp3[:4] == b"RIFF":
            return mp3
        import subprocess, tempfile, os
        tmp_in = None
        tmp_out = None
        try:
            with tempfile.NamedTemporaryFile(suffix=".mp3", delete=False) as f:
                f.write(mp3)
                tmp_in = f.name
            tmp_out = tmp_in + ".wav"
            p = subprocess.run(
                ["ffmpeg", "-hide_banner", "-loglevel", "error", "-y",
                 "-i", tmp_in, "-ac", "1", "-ar", "24000", tmp_out],
                stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, timeout=60,
            )
            if p.returncode == 0 and os.path.exists(tmp_out):
                with open(tmp_out, "rb") as f:
                    out = f.read()
                if out[:4] == b"RIFF":
                    return out
        except Exception:
            pass
        finally:
            for pth in (tmp_in, tmp_out):
                try:
                    if pth and os.path.exists(pth):
                        os.unlink(pth)
                except Exception:
                    pass
        return mp3


# ==========================================================================
# 注册表
# ==========================================================================
def build_registry() -> Dict[str, BaseEngine]:
    return {
        "paraformer": ParaformerAsrEngine(),
        "qwen3": Qwen3AsrEngine(),
        "melo": MeloTtsEngine(),
        "suxin": SuxinTtsEngine(),
        "moss": MossTtsEngine(),
        "edge": EdgeTtsEngine(),
    }
