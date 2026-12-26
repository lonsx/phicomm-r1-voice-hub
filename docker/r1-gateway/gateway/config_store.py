"""R1 Docker 语音网关统一持久化配置存储。

ASR / TTS / NLU / AI 大模型配置均在容器本地 JSON 持久化（默认 /data/gateway_config.json），
音箱端无需透传任何 API Key 即可直接调用。Home Assistant 与和风/实时天气执行保留在音箱端侧，
网关 /nlu 识别到 HOME_ASSISTANT 或 WEATHER 意图后直接返回结构化结果交由音箱拿本地凭据执行。
"""
import copy
import json
import os
import re
import threading
import time
from pathlib import Path
from typing import Any, Dict, List

DEFAULT_SYSTEM_PROMPT = (
    "你是斐讯R1智能音箱的语音助手。用简短、口语化的中文回答（一两句话为宜，除非用户要求详细）。"
    "直接输出纯文本，禁止使用 Markdown 符号（星号、井号等）。"
    "用户说\"再来一首/再来一次/换一个\"这类指代时，延续上一轮的作者或主题。"
    "用户请求诗词（如\"来一首李白的诗\"）时：必须先单独输出一行短句报诗名和作者，"
    "然后再念诗文——超过八句默认只念前四到六句，明确要求完整/全诗时再念完整。"
    "若用户明确要求执行设备动作，可在回复最前面附带一个指令标签后再用简短口语确认："
    "点歌用 [CMD:music|歌名或歌手]，听书用 [CMD:book|书名]，"
    "播控用 [CMD:pause]、[CMD:resume]、[CMD:next]、[CMD:prev]、[CMD:stop]，"
    "调音量用 [CMD:volume|0到100]，睡眠定时用 [CMD:sleep|分钟数]，"
    "音箱灯光用 [CMD:light|demo/rainbow/breath/aurora/marquee/spectrum/on/off]（其中 demo 与各种灯效会立即临时演示 10 秒后自动恢复原设置）。"
    "如果用户要求展示/操控灯光，必须在回复最开头输出 [CMD:light|...] 标签后再用简短口语说明；未输出标签时不要声称已经操控或展示了灯光。"
    "普通问答与聊天不要输出任何 [CMD:...] 标签。"
)

ALL_ASR_ENGINES = ("doubao", "doubao_ime", "doubao_web", "sf", "xf", "local")
ALL_TTS_ENGINES = ("doubao", "doubao_web", "edge", "xf", "local")

DEFAULT_CONFIG: Dict[str, Any] = {
    # 基础设置
    "allow_header_override": False,  # 默认纯容器管理，免音箱传凭据；打开可兼容旧版请求头覆盖
    "chat_rounds": 5,
    "ack_texts": ["诶……", "在呢", "有什么可以帮你", "我在", "嗯"],
    "fallback_text": "网络故障，请稍后重试",

    # ASR 语音识别设置（支持 race 并发竞速 & priority 顺序主备）
    "asr_mode": "race",              # race | priority
    "asr_chain": ["doubao", "sf", "xf"],
    "asr_timeout_s": 5.0,
    "asr_require_cjk": True,

    # 豆包 ASR / TTS（支持逗号或换行填多个值作为主备）
    "doubao_app_id": os.environ.get("DOUBAO_APP_ID", ""),
    "doubao_token": os.environ.get("DOUBAO_TOKEN", ""),
    "doubao_asr_resource": os.environ.get("DOUBAO_ASR_RESOURCE", "volc.seedasr.sauc.duration"),
    "doubao_asr_stream": True,
    "doubao_tts_app_id": os.environ.get("DOUBAO_TTS_APP_ID", ""),
    "doubao_tts_token": os.environ.get("DOUBAO_TTS_TOKEN", ""),
    "doubao_tts_resource": os.environ.get("DOUBAO_TTS_RESOURCE", "seed-tts-2.0"),
    "doubao_tts_stream": True,
    "doubao_voice": os.environ.get("DOUBAO_VOICE", "zh_female_vv_uranus_bigtts"),

    # 豆包输入法免费 ASR（复刻 doubao-asr-free · 零配置自动注册）
    "doubao_ime_enable_punc": True,
    "doubao_ime_app_name": "com.android.chrome",
    "doubao_ime_realtime": False,
    # 豆包网页账号 ASR（WSS 裸 PCM 流式分块）
    "doubao_web_asr_stream": True,

    # 硅基流动 ASR（支持多 Key / 多模型主备）
    "sf_base_url": os.environ.get("SF_BASE", "https://api.siliconflow.cn"),
    "sf_api_key": os.environ.get("SF_API_KEY", ""),
    "sf_asr_model": os.environ.get("SF_ASR_MODEL", "FunAudioLLM/SenseVoiceSmall"),

    # 讯飞 IAT ASR + TTS（支持逗号或换行填多个三元组作为主备）
    "xf_app_id": os.environ.get("XF_APP_ID", ""),
    "xf_api_key": os.environ.get("XF_API_KEY", ""),
    "xf_api_secret": os.environ.get("XF_API_SECRET", ""),
    "xf_iat_pace_s": float(os.environ.get("XF_IAT_PACE_S", "0.0")),
    "xf_asr_stream": True,
    "xf_tts_stream": True,
    "xf_voice": os.environ.get("XF_VCN", "xiaoyan"),

    # TTS 语音合成设置（按优先级链故障转移）
    "tts_chain": ["doubao", "edge", "xf"],
    "tts_timeout_s": 8.0,
    "edge_voice": os.environ.get("EDGE_VOICE", "zh-CN-XiaoxiaoNeural"),
    "edge_tts_stream": True,

    # 豆包网页账号 TTS（复刻 callmerio/doubao-tts & VanillaNahida/doubao-tts-webui，复用扫码 Cookie）
    "doubao_web_tts_voice": os.environ.get("DOUBAO_WEB_TTS_VOICE", "zh_female_taozi_conversation_v4_wvae_bigtts"),
    "doubao_web_tts_format": os.environ.get("DOUBAO_WEB_TTS_FORMAT", "aac"),
    "doubao_web_tts_speed": 0.0,
    "doubao_web_tts_pitch": 0.0,
    "doubao_web_tts_stream": True,

    # 本地 CPU 小模型服务（docker/r1-speech，默认端口 8099）
    "local_speech_url": os.environ.get("LOCAL_SPEECH_URL", ""),
    "local_asr_engine": os.environ.get("LOCAL_ASR_ENGINE", "auto"),      # auto | paraformer | qwen3 | quality
    "local_tts_engine": os.environ.get("LOCAL_TTS_ENGINE", "auto"),      # auto | melo | suxin | moss
    "local_tts_voice": os.environ.get("LOCAL_TTS_VOICE", ""),            # 空=跟随 r1-speech 默认音色
    "local_tts_format": os.environ.get("LOCAL_TTS_FORMAT", "mp3"),       # mp3 | wav（wav 零转码直出）
    "local_tts_stream": True,                                            # 按引擎流式探测结果自动启用 /tts_stream
    "local_timeout_s": float(os.environ.get("LOCAL_TIMEOUT_S", "12.0")),

    # NLU 与 AI 大模型兜底设置
    "nlu_enabled": True,
    "ai_enabled": True,
    "ai_base_url": os.environ.get("AI_BASE_URL", ""),
    "ai_api_key": os.environ.get("AI_API_KEY", ""),
    "ai_model": os.environ.get("AI_MODEL", ""),
    "ai_temperature": 0.7,
    "ai_max_tokens": 1024,
    "ai_stream": True,
    "ai_prompt": DEFAULT_SYSTEM_PROMPT,

    # AI 备用模型（主模型限流/超时/失败自动切换）
    "ai_backup_enabled": False,
    "ai_backup_base_url": os.environ.get("AI_BACKUP_BASE_URL", ""),
    "ai_backup_api_key": os.environ.get("AI_BACKUP_API_KEY", ""),
    "ai_backup_model": os.environ.get("AI_BACKUP_MODEL", ""),
}

_LOCK = threading.RLock()
_CACHE: Dict[str, Any] = {}


def config_path() -> Path:
    explicit = os.environ.get("GW_CONFIG_FILE", "").strip()
    if explicit:
        return Path(explicit)
    data_dir = os.environ.get("GW_DATA_DIR", "/data").strip() or "/data"
    return Path(data_dir) / "gateway_config.json"


def split_tokens(raw: Any) -> List[str]:
    """拆分逗号/分号/换行分隔的主备值列表并去重保序。"""
    if raw is None:
        return []
    if isinstance(raw, (list, tuple)):
        items = [str(x).strip() for x in raw]
    else:
        items = [x.strip() for x in re.split(r"[,;，；\r\n]+", str(raw))]
    out: List[str] = []
    seen = set()
    for it in items:
        if not it or it in seen:
            continue
        seen.add(it)
        out.append(it)
    return out


def _normalize_chain(raw: Any, allowed: tuple, fallback: List[str]) -> List[str]:
    alias = {
        "sf_direct": "sf",
        "siliconflow": "sf",
        "xfyun": "xf",
        "edge_tts": "edge",
        "doubao_free": "doubao_ime",
        "doubaoime": "doubao_ime",
        "doubao_say": "doubao_web",
        "doubaosay": "doubao_web",
        "r1_speech": "local",
        "r1-speech": "local",
        "local_speech": "local",
        "local_asr": "local",
        "local_tts": "local",
    }
    out: List[str] = []
    for tok in split_tokens(raw):
        k = alias.get(tok.lower(), tok.lower())
        if k in allowed and k not in out:
            out.append(k)
    return out if out else list(fallback)


def _coerce_config(raw: Dict[str, Any]) -> Dict[str, Any]:
    cfg = copy.deepcopy(DEFAULT_CONFIG)
    if not isinstance(raw, dict):
        return cfg

    for k, v in raw.items():
        if k not in DEFAULT_CONFIG:
            continue
        if k == "asr_chain":
            cfg[k] = _normalize_chain(v, ALL_ASR_ENGINES, DEFAULT_CONFIG["asr_chain"])
        elif k == "tts_chain":
            cfg[k] = _normalize_chain(v, ALL_TTS_ENGINES, DEFAULT_CONFIG["tts_chain"])
        elif k == "asr_mode":
            m = str(v or "race").strip().lower()
            cfg[k] = m if m in ("race", "priority") else "race"
        elif k == "ack_texts":
            lst = split_tokens(v)
            cfg[k] = lst if lst else list(DEFAULT_CONFIG["ack_texts"])
        elif k in ("sf_base_url", "ai_base_url", "ai_backup_base_url", "local_speech_url"):
            u = str(v or "").strip()
            cfg[k] = u.rstrip("/") if (not u or u.startswith(("http://", "https://"))) else ""
        elif k == "local_asr_engine":
            m = str(v or "auto").strip().lower()
            cfg[k] = m if m in ("auto", "paraformer", "qwen3", "quality") else "auto"
        elif k == "local_tts_engine":
            m = str(v or "auto").strip().lower()
            cfg[k] = m if m in ("auto", "melo", "suxin", "moss") else "auto"
        elif k == "local_tts_format":
            m = str(v or "mp3").strip().lower()
            cfg[k] = m if m in ("mp3", "wav") else "mp3"
        elif isinstance(DEFAULT_CONFIG[k], bool):
            if isinstance(v, bool):
                cfg[k] = v
            else:
                cfg[k] = str(v).strip().lower() in ("1", "true", "yes", "on")
        elif isinstance(DEFAULT_CONFIG[k], int):
            try:
                cfg[k] = int(float(v))
            except Exception:
                pass
        elif isinstance(DEFAULT_CONFIG[k], float):
            try:
                cfg[k] = float(v)
            except Exception:
                pass
        else:
            cfg[k] = "" if v is None else str(v).strip()

    cfg["chat_rounds"] = max(1, min(20, int(cfg["chat_rounds"])))
    cfg["asr_timeout_s"] = max(2.0, min(30.0, float(cfg["asr_timeout_s"])))
    cfg["tts_timeout_s"] = max(2.0, min(30.0, float(cfg["tts_timeout_s"])))
    cfg["ai_temperature"] = max(0.0, min(2.0, float(cfg["ai_temperature"])))
    cfg["ai_max_tokens"] = max(64, min(8192, int(cfg["ai_max_tokens"])))
    cfg["xf_iat_pace_s"] = max(0.0, min(0.04, float(cfg["xf_iat_pace_s"])))
    cfg["doubao_web_tts_speed"] = max(-1.0, min(1.0, float(cfg["doubao_web_tts_speed"])))
    cfg["doubao_web_tts_pitch"] = max(-1.0, min(1.0, float(cfg["doubao_web_tts_pitch"])))
    cfg["local_timeout_s"] = max(2.0, min(180.0, float(cfg["local_timeout_s"])))
    # 豆包网页 TTS 服务端已拒绝 mp3（710020702），统一规范为 aac
    cfg["doubao_web_tts_format"] = "aac"
    if not cfg["ai_prompt"]:
        cfg["ai_prompt"] = DEFAULT_SYSTEM_PROMPT
    return cfg


def load_config(force_reload: bool = False) -> Dict[str, Any]:
    global _CACHE
    with _LOCK:
        if _CACHE and not force_reload:
            return copy.deepcopy(_CACHE)
        p = config_path()
        raw: Dict[str, Any] = {}
        if p.exists():
            try:
                raw = json.loads(p.read_text(encoding="utf-8"))
            except Exception:
                raw = {}
        cfg = _coerce_config(raw)
        _CACHE = copy.deepcopy(cfg)
        return cfg


def save_config(patch: Dict[str, Any]) -> Dict[str, Any]:
    global _CACHE
    with _LOCK:
        cur = load_config()
        merged = dict(cur)
        if isinstance(patch, dict):
            for k, v in patch.items():
                if k in DEFAULT_CONFIG:
                    merged[k] = v
        cfg = _coerce_config(merged)
        p = config_path()
        p.parent.mkdir(parents=True, exist_ok=True)
        tmp = p.with_name(f".{p.name}.{os.getpid()}.{time.time_ns()}.tmp")
        tmp.write_text(json.dumps(cfg, ensure_ascii=False, indent=2), encoding="utf-8")
        tmp.replace(p)
        _CACHE = copy.deepcopy(cfg)
        return copy.deepcopy(cfg)


def pair_doubao_creds(cfg: Dict[str, Any], for_tts: bool = False):
    """对齐音箱 DoubaoClient.splitDoubaoCredentials：支持 AppID+Token 或纯 Token。"""
    ids = split_tokens(cfg.get("doubao_tts_app_id") if for_tts else cfg.get("doubao_app_id"))
    toks = split_tokens(cfg.get("doubao_tts_token") if for_tts else cfg.get("doubao_token"))
    if for_tts and not toks and not ids:
        ids = split_tokens(cfg.get("doubao_app_id"))
        toks = split_tokens(cfg.get("doubao_token"))
    if not toks:
        return []
    n = max(len(ids), len(toks))
    out = []
    for i in range(n):
        aid = ids[i] if i < len(ids) else (ids[-1] if ids else "")
        tk = toks[i] if i < len(toks) else toks[-1]
        if tk:
            out.append((aid, tk))
    return out


def pair_xf_creds(cfg: Dict[str, Any]):
    """支持多组讯飞 (AppID, APIKey, APISecret) 主备列表。"""
    ids = split_tokens(cfg.get("xf_app_id"))
    keys = split_tokens(cfg.get("xf_api_key"))
    secs = split_tokens(cfg.get("xf_api_secret"))
    if not (ids and keys and secs):
        return []
    n = min(len(ids), len(keys), len(secs))
    out = []
    for i in range(n):
        aid, ak, sec = ids[i], keys[i], secs[i]
        if aid and ak and sec:
            out.append((aid, ak, sec))
    return out
