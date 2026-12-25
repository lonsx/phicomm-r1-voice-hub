"""路由、配置与内存闸门。

2026-12-25 v0.3 架构（TTS 四层 + ASR 两层，均可通过 Web 控制台热切换）：
* TTS 主：MeloTTS（44.1k，RTF 0.55）—— 默认
* TTS 备用：Suxin-Light（22.05k，RTF 0.044，原生流式）—— 默认
* TTS 克隆/多音色：MOSS-TTS-Nano（按需加载，用完即卸）
* 兜底：Edge-TTS（云端）
* ASR 主：Paraformer zh small int8（~200MB，RTF 0.02）
* ASR 高质量：Qwen3-ASR-0.6B int8 ONNX（~1.6G，RTF 0.45，带标点）

配置持久化在 /data/config.json，Web 控制台 / 页面修改后即时生效。
"""
from __future__ import annotations

import json
import os
import threading
import time
from typing import Dict, List, Optional, Tuple

from engines import (
    EDGE_DEFAULT_VOICE,
    EDGE_VOICE_RE,
    MOSS_DEFAULT_VOICE,
    VOICE_NAME_RE,
    VOICES_DIR,
    moss_builtin_voices,
)

DATA_DIR = os.environ.get("R1_DATA_DIR", "/data")
CONFIG_PATH = os.path.join(DATA_DIR, "config.json")

# 实测口径（GB）
MEM = {
    "paraformer": 0.20,
    "qwen3": 1.63,
    "melo": 0.45,
    "suxin": 0.23,
    "moss": 2.10,
    "edge": 0.05,
}

BUDGET_G = float(os.environ.get("R1_MEM_BUDGET_G", "9.5"))
IDLE_UNLOAD_S_ASR = float(os.environ.get("R1_IDLE_ASR_S", "1800"))
IDLE_UNLOAD_S_TTS = float(os.environ.get("R1_IDLE_TTS_S", "1800"))
LOAD_MODE = os.environ.get("R1_LOAD", "hot")  # hot | all | lazy

# 启动热加载（纯本地离线模型；moss 按需加载或按 moss_keep 常驻）
HOT_ENGINES = ("paraformer", "qwen3", "melo", "suxin")

TTS_ENGINES = ("melo", "suxin", "moss")
ASR_ENGINES = ("paraformer", "qwen3")

TTS_ALIASES = {
    "melo": "melo", "melotts": "melo", "melo-tts": "melo",
    "suxin": "suxin", "suxin-light": "suxin", "suxinlight": "suxin",
    "moss": "moss", "moss-tts": "moss", "moss-tts-nano": "moss",
}
ASR_ALIASES = {
    "paraformer": "paraformer", "para": "paraformer", "pf": "paraformer",
    "qwen3": "qwen3", "qwen3-asr": "qwen3", "qwen3asr": "qwen3",
}

DEFAULT_CONFIG = {
    "tts_primary": os.environ.get("R1_TTS_PRIMARY", "melo"),
    "tts_fallback": os.environ.get("R1_TTS_FALLBACK", "suxin"),
    # 多音色 TTS 引擎的默认音色（2026-12-25 v0.3.1）
    "moss_voice": os.environ.get("R1_MOSS_VOICE", MOSS_DEFAULT_VOICE),
    "edge_voice": os.environ.get("R1_EDGE_VOICE", EDGE_DEFAULT_VOICE),
    # v0.4.0：MOSS 常驻（内存足够时保持已加载，免去每次 5–7s 重载；RSS 超阈值/空闲超时自动释放）
    "moss_keep": os.environ.get("R1_MOSS_KEEP", "1"),
    "asr_primary": os.environ.get("R1_ASR_PRIMARY", "paraformer"),
    "asr_quality": os.environ.get("R1_ASR_QUALITY", "qwen3"),
}

CONFIG_KEYS = ("tts_primary", "tts_fallback", "moss_voice", "edge_voice", "moss_keep", "asr_primary", "asr_quality")


def _norm_moss_voice(v: str) -> Tuple[Optional[str], Optional[str]]:
    """校验/规范化 MOSS 音色：内置名（大小写不敏感）或 clone:<name>（需存在）。空 → 默认。"""
    v = (v or "").strip()
    if not v:
        return MOSS_DEFAULT_VOICE, None
    builtins = moss_builtin_voices()
    low = {b.lower(): b for b in builtins}
    if v.lower() in low:
        return low[v.lower()], None
    if v.startswith("clone:"):
        cname = v.split(":", 1)[1].strip()
        if not VOICE_NAME_RE.match(cname):
            return None, "moss_voice 的克隆音色名只能包含字母数字_-，长度 1-32"
        if not os.path.exists(os.path.join(VOICES_DIR, cname + ".wav")):
            return None, f"moss_voice 指定的克隆音色不存在：{cname}（请先上传）"
        return "clone:" + cname, None
    return None, f"moss_voice 必须是 MOSS 内置音色之一 {builtins} 或 clone:<克隆名>"


def _norm_edge_voice(v: str) -> Tuple[Optional[str], Optional[str]]:
    v = (v or "").strip()
    if not v:
        return EDGE_DEFAULT_VOICE, None
    if not EDGE_VOICE_RE.match(v):
        return None, "edge_voice 必须是 Edge-TTS 的 *Neural 音色名，如 zh-CN-XiaoxiaoNeural"
    return v, None


def _validate_config(cfg: dict) -> Tuple[Optional[dict], Optional[str]]:
    """校验并规范化配置。返回 (cfg, err)。"""
    out = dict(DEFAULT_CONFIG)

    tp = str(cfg.get("tts_primary", out["tts_primary"])).lower().strip()
    tf = str(cfg.get("tts_fallback", out["tts_fallback"])).lower().strip()
    # 兼容旧 config.json 中曾配置的 edge 兜底（现已移除，交由 r1-gateway 侧在线回退）
    if tp == "edge":
        tp = "melo"
    if tf == "edge":
        tf = "suxin" if tp != "suxin" else ""
    ap = str(cfg.get("asr_primary", out["asr_primary"])).lower().strip()
    aq = str(cfg.get("asr_quality", out["asr_quality"])).lower().strip()

    if tp not in TTS_ENGINES:
        return None, f"tts_primary 必须是 {TTS_ENGINES} 之一"
    if tf and tf not in TTS_ENGINES:
        return None, f"tts_fallback 必须是 {TTS_ENGINES} 之一或空"
    if tf == tp:
        return None, "tts_fallback 不能与 tts_primary 相同（如不需要备用请留空）"
    if ap not in ASR_ENGINES:
        return None, f"asr_primary 必须是 {ASR_ENGINES} 之一"
    if aq not in ASR_ENGINES:
        return None, f"asr_quality 必须是 {ASR_ENGINES} 之一"

    mv, err = _norm_moss_voice(str(cfg.get("moss_voice", out["moss_voice"]) or ""))
    if err:
        return None, err
    ev, err = _norm_edge_voice(str(cfg.get("edge_voice", out["edge_voice"]) or ""))
    if err:
        return None, err
    mk = str(cfg.get("moss_keep", out["moss_keep"])).strip().lower()
    if mk in ("1", "true", "yes", "on"):
        mk = "1"
    elif mk in ("0", "false", "no", "off"):
        mk = "0"
    else:
        return None, "moss_keep 必须是 1（常驻）或 0（用完即卸）"

    out["tts_primary"], out["tts_fallback"] = tp, tf
    out["moss_voice"], out["edge_voice"], out["moss_keep"] = mv, ev, mk
    out["asr_primary"], out["asr_quality"] = ap, aq
    return out, None


class Router:
    def __init__(self, registry: dict):
        self.registry = registry
        self._lock = threading.RLock()
        self._log: List[Dict] = []
        self.config: Dict = dict(DEFAULT_CONFIG)
        self._load_config()

    # ---------- 配置持久化 ----------
    def _load_config(self):
        try:
            if os.path.exists(CONFIG_PATH):
                with open(CONFIG_PATH, "r", encoding="utf-8") as f:
                    raw = json.load(f)
                cfg, err = _validate_config(raw)
                if cfg:
                    self.config = cfg
        except Exception:
            pass

    def _save_config(self):
        try:
            os.makedirs(DATA_DIR, exist_ok=True)
            with open(CONFIG_PATH + ".tmp", "w", encoding="utf-8") as f:
                json.dump(self.config, f, ensure_ascii=False, indent=2)
            os.replace(CONFIG_PATH + ".tmp", CONFIG_PATH)
        except Exception:
            pass

    def update_config(self, patch: dict) -> Tuple[Optional[dict], Optional[str]]:
        with self._lock:
            merged = dict(self.config)
            for k in CONFIG_KEYS:
                if k in patch:
                    merged[k] = patch[k]
            cfg, err = _validate_config(merged)
            if err or cfg is None:
                return None, err or "invalid config"
            self.config = cfg
            self._save_config()
            return cfg, None

    def _mem(self, name: str) -> float:
        return MEM.get(name, 1.0)

    # ---------- 查看状态 ----------
    def loaded(self) -> List[str]:
        return [k for k, e in self.registry.items() if e.loaded]

    def mem_used_g(self) -> float:
        return sum(self._mem(k) for k, e in self.registry.items() if e.loaded)

    def status(self) -> Dict:
        return {
            "budget_g": BUDGET_G,
            "used_g": round(self.mem_used_g(), 2),
            "mode": LOAD_MODE,
            "config": dict(self.config),
            "engines": {
                k: {
                    "loaded": e.loaded,
                    "kind": e.kind,
                    "mem_est_g": self._mem(k),
                    "size_mb": e.size_mb,
                    "idle_age_s": round(max(0.0, time.time() - e.last_used), 1) if e.last_used else None,
                    "error": e.error or None,
                }
                for k, e in self.registry.items()
            },
        }

    # ---------- 互斥闸门 ----------
    def _evict_until_fit(self, need_g: float, keep: str) -> bool:
        now = time.time()

        def _try_unload(k: str) -> bool:
            if k == keep or not self.registry[k].loaded:
                return False
            try:
                self.registry[k].unload()
            except Exception:
                self.registry[k].loaded = False
            self._log.append({"t": now, "evict": k})
            return True

        for k in sorted(
            [k for k, e in self.registry.items() if k != keep and e.loaded and k in ("moss", "qwen3")],
            key=lambda k: (self.registry[k].last_used or 0.0),
        ):
            _try_unload(k)
            if self.mem_used_g() + need_g <= BUDGET_G:
                return True
        return self.mem_used_g() + need_g <= BUDGET_G

    def ensure_loaded(self, name: str, allow_evict: bool = True) -> Tuple[bool, str]:
        e = self.registry.get(name)
        if e is None:
            return False, f"unknown engine {name}"
        with self._lock:
            if e.loaded:
                e.touch()
                return True, "already-loaded"
            need = self._mem(name)
            if self.mem_used_g() + need > BUDGET_G:
                if allow_evict:
                    if not self._evict_until_fit(need, keep=name):
                        return False, "mem-gate"
                else:
                    return False, "mem-gate"
            try:
                e.load()
                e.touch()
                return True, "loaded"
            except Exception as ex:  # pragma: no cover
                e.error = f"{type(ex).__name__}: {ex}"
                return False, e.error

    # ---------- 路由选择 ----------
    def normalize_tts(self, engine: str) -> Optional[str]:
        e = (engine or "").lower().strip()
        return TTS_ALIASES.get(e)

    def tts_order(self, engine: str = "auto", edge_enabled: bool = False) -> List[str]:
        """返回纯本地 TTS 尝试顺序。auto = primary → fallback（失败由网关侧回退在线 API）。"""
        e = (engine or "auto").lower().strip()
        order: List[str] = []
        if e in ("", "auto"):
            p = self.config["tts_primary"]
            f = self.config["tts_fallback"]
            order.append(p)
            if f and f != p:
                order.append(f)
        else:
            name = self.normalize_tts(e)
            order.append(name or self.config["tts_primary"])
        return order

    # ---------- 多音色引擎的默认音色（v0.3.1）----------
    def is_moss_voice(self, voice: str) -> bool:
        v = (voice or "").strip()
        if not v:
            return False
        if v.startswith("clone:"):
            return True
        return v.lower() in {b.lower() for b in moss_builtin_voices()}

    def voice_for(self, engine: str, requested: str = "") -> str:
        """解析某引擎本次合成应使用的音色。

        * 请求中显式音色且与引擎兼容 → 优先用请求的
        * 否则用配置里的默认音色（moss_voice / edge_voice）
        * 单音色引擎（melo/suxin）忽略音色
        """
        req = (requested or "").strip()
        if engine == "moss":
            if req.startswith("clone:"):
                cname = req.split(":", 1)[1].strip()
                if VOICE_NAME_RE.match(cname) and os.path.exists(os.path.join(VOICES_DIR, cname + ".wav")):
                    return "clone:" + cname
                req = ""
            if req:
                low = {b.lower(): b for b in moss_builtin_voices()}
                if req.lower() in low:
                    return low[req.lower()]
            cfgv = (self.config.get("moss_voice") or MOSS_DEFAULT_VOICE).strip()
            if cfgv.startswith("clone:"):
                cname = cfgv.split(":", 1)[1].strip()
                if not (VOICE_NAME_RE.match(cname) and os.path.exists(os.path.join(VOICES_DIR, cname + ".wav"))):
                    return MOSS_DEFAULT_VOICE
            builtins = moss_builtin_voices()
            if builtins and cfgv not in builtins and not cfgv.startswith("clone:"):
                return MOSS_DEFAULT_VOICE
            return cfgv or MOSS_DEFAULT_VOICE
        if engine == "edge":
            if EDGE_VOICE_RE.match(req):
                return req
            return self.config.get("edge_voice") or EDGE_DEFAULT_VOICE
        return ""

    def on_clone_deleted(self, cname: str) -> bool:
        """删除克隆音色后，若它正被配置为 moss_voice 默认音色 → 回退到内置默认。"""
        with self._lock:
            if self.config.get("moss_voice") == "clone:" + cname:
                self.config["moss_voice"] = MOSS_DEFAULT_VOICE
                self._save_config()
                return True
        return False

    def asr_name(self, engine: str = "auto") -> str:
        e = (engine or "auto").lower().strip()
        if e in ("", "auto"):
            return self.config["asr_primary"]
        if e in ("quality", "high", "best"):
            return self.config["asr_quality"]
        if e == "primary":
            return self.config["asr_primary"]
        return ASR_ALIASES.get(e, self.config["asr_primary"])

    def pick_asr(self, engine: str, text_hint: str = "") -> str:
        """兼容旧接口。"""
        return self.asr_name(engine)

    def pick_tts(self, engine: str, text: str = "") -> str:
        """兼容旧接口：返回首选 TTS 引擎名。"""
        return self.tts_order(engine)[0]

    # ---------- 空闲回收 ----------
    def idle_sweep(self) -> List[str]:
        now = time.time()
        freed = []
        with self._lock:
            for k, e in self.registry.items():
                if not e.loaded or k in HOT_ENGINES:
                    continue
                limit = IDLE_UNLOAD_S_TTS if e.kind == "tts" else IDLE_UNLOAD_S_ASR
                if e.last_used and (now - e.last_used) > limit:
                    try:
                        e.unload()
                        freed.append(k)
                    except Exception:
                        e.loaded = False
        return freed

    def log(self) -> List[Dict]:
        return self._log[-60:]


class IdleSweeper:
    """后台线程：每 30s 调一次 router.idle_sweep()。"""

    def __init__(self, router: Router, interval: float = 30.0):
        self.router = router
        self.interval = interval
        self._stop = threading.Event()
        self._t: Optional[threading.Thread] = None

    def start(self):
        def _run():
            while not self._stop.wait(self.interval):
                try:
                    self.router.idle_sweep()
                except Exception:
                    pass
        self._t = threading.Thread(target=_run, name="idle-sweeper", daemon=True)
        self._t.start()

    def stop(self):
        self._stop.set()
