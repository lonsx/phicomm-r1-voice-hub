"""R1 Docker 语音网关全量 NLU 意图决策引擎（1:1 复刻音箱端 IntentRouter）。

优先级完全对齐音箱端 IntentRouter.java：
  1. 睡眠定时 / 闹钟提醒 / 查时间 / 当前播放查询
  2. 退出对话 / 关闭响铃 / 播控 / 音量 / 闹钟音量 / 进度定位 / 语音报时 / 切换音源
  3. 有声书 / 我的节目收藏与续播 / 新闻与广播电台（蜻蜓FM/央视之声）
  4. 歌曲收藏 / 播放模式 / 音效 / 蓝牙 / 投屏 / 休眠 / 音色 / 小爱 / 网易雷达播客
  5. 音箱氛围灯与纯夜灯（对含房间/家电词的智能家居指令主动避让）
  6. 智能家居与天气查询（允许正常疑问句查询）
  7. 点歌（随机在线 / 按歌手连播 / 精准歌名解析，排除科普百科问答）
  8. 兜底交给 Home Assistant 原生代理 || 容器大模型，并支持 [CMD:...] 指令回流
"""
import datetime
import re
from typing import Any, Dict, Optional

NUM_CHARS = r"\d一二两三四五六七八九十百半"

P_EXIT_1 = re.compile(r"^(?:请|我要|好了)?(?:退出|退下)(?!(?:播放|音乐|歌|休眠)).{0,3}$")
P_EXIT_2 = re.compile(r"^(?:请|我要|好了)?(?:结束|退出)(?:对话|聊天)(?:吧)?$|^(?:再见|拜拜|闭嘴)$|^没(?:有)?叫你.{0,3}$")

P_ALARM_DISMISS = re.compile(r"^(?:请|帮我|给我)?(?:关闭|停止|取消|关掉)闹钟(?:吧)?$|^别响了$")
P_STOP = re.compile(r"^(?:请|帮我|给我|把(?:当前)?(?:音乐|歌|歌曲))?(?:退出|停止|关闭|结束)播放(?:音乐|歌曲|吧|了)?$|^停止(?:吧)?$|^别唱了$|^闭声$")
P_PAUSE = re.compile(r"^(?:请|帮我|给我|先)?(?:把(?:当前)?(?:音乐|歌|歌曲|播放))?暂停(?:播放|音乐|歌曲|一下|吧|了)?$|^暂停(?:播放|音乐|歌曲|一下|吧)?$")
P_RESUME = re.compile(r"^(?:请|帮我|给我)?(?:继续|恢复).{0,2}(?:播放|播)(?:音乐|歌曲|吧)?$|^继续(?:播|播放|吧)?$")
P_NEXT = re.compile(r"^(?:请|帮我|给我|播放|放|换|切|来)?(?:下一首|换一首|下一曲|切歌|切一首)(?:吧|歌)?$")
P_PREV = re.compile(r"^(?:请|帮我|给我|播放|放|换|切|来)?(?:上一首|前一首|上一曲|回到上一首)(?:吧|歌)?$")

P_ALARM_VOL = re.compile(
    r"^(?:请|帮我|给我|把)?闹钟(?:的)?(?:音量|声音)(?:调[到成至]|设[为定到]?|[到成至])?(\d{1,3}|[一二两三四五六七八九十百]{1,4})%?$"
    r"|^(?:请|帮我|给我|把)?闹钟(?:的)?(?:音量|声音).{0,2}(调大|放大|增大|升高|大一点|大点|调小|放小|减小|调低|降低|小一点|小点|低一点|低点).*$"
)
P_SET_VOL = re.compile(
    r"^(?:请|帮我|给我|把)?(?:音量|声音)(?:调[到成至]|设[为定到]?|[到成至])(\d{1,3}|[一二两三四五六七八九十百]{1,4})%?$|^(?:把)?(?:音量|声音)(\d{1,3})%?$"
)
P_VOL_UP = re.compile(
    r"^(?:请|帮我|给我|把)?(?:音量|声音)(?:调大|放大|增大|加大|调高|提高|加高|拉高|增高|升高|大一点|大点|高一点|高点)(?:一点|一些|点|吧)?$"
    r"|^(?:请|帮我|给我)?(?:增大|调大|放大|加大|调高|提高|加高|拉高|增高|升高)(?:一点|一些)?音量(?:一点|一些|点|吧)?$"
    r"|^(?:声音大一点|声音大点|声音高一点|声音高点|大声一点|大声点|大点声|音量大点|音量高点|音量大|音量高|声音大|声音高)(?:吧)?$"
)
P_VOL_DOWN = re.compile(
    r"^(?:请|帮我|给我|把)?(?:音量|声音)(?:调小|放小|减小|调低|降低|压低|放低|减弱|小一点|小点|低一点|低点)(?:一点|一些|点|吧)?$"
    r"|^(?:请|帮我|给我)?(?:减小|调小|放小|调低|降低|压低|放低|减弱)(?:一点|一些)?音量(?:一点|一些|点|吧)?$"
    r"|^(?:声音小一点|声音小点|声音低一点|声音低点|小声一点|小声点|小点声|音量小点|音量低点|音量小|音量低|声音小|声音低)(?:吧)?$"
)
P_SEEK_REL = re.compile(rf"^(?:请|帮我|把(?:当前)?(?:音乐|歌))?(快进|快退)([{NUM_CHARS}]{{1,3}})(?:个)?(分钟|分|秒钟|秒)(?:吧)?$")
P_SEEK_ABS = re.compile(rf"^(?:请|帮我)?(?:从|跳到|定位到)([{NUM_CHARS}]{{1,3}})(?:个)?(分钟|分|小时)(?:([{NUM_CHARS}]{{1,2}})秒)?(?:开始)?(?:播放|听)?(?:吧)?$")

P_PLAYER_INFO = re.compile(
    r"^(?:请|请问|帮我|给我)?(?:查询|查看|查一下)(?:当前|现在)?(?:正在)?(?:播放|放|播)?(?:的)?(?:歌曲|歌|曲子|信息|内容)?$"
    r"|^(?:请|请问)?(?:播放信息|当前(?:正在)?播放(?:的)?(?:歌曲|歌|曲子|音乐|信息))$"
    r"|^(?:请问)?(?:当前|现在)(?:正在)?(?:播放|放|播)(?:的)?(?:是)?(?:什么|啥|哪首)?(?:歌|歌曲|曲子)?(?:啊|呀|呢|吗)?$"
    r"|^(?:请问)?(?:正在)?(?:播放|放|播)(?:的)?(?:是)(?:什么|啥|哪首)(?:歌|歌曲|曲子)?(?:啊|呀|呢|吗)?$"
    r"|^(?:请问)?正在(?:播放|放|播)(?:的)?(?:什么|啥|哪首)(?:歌|歌曲|曲子)(?:啊|呀|呢|吗)?$"
    r"|^(?:请问)?这(?:首)?(?:歌)?(?:是)?(?:什么|啥|哪首)(?:歌|歌曲|曲子)?(?:啊|呀|呢|吗)?$"
    r"|^(?:请问)?(?:这首歌)?(?:是)?(?:叫什么|歌名是什么|谁唱的|歌手是谁)(?:啊|呀|呢|吗)?$"
    r"|^谁唱的(?:啊|呀|呢|吗)?$"
)
P_TIME_REPORT = re.compile(r"^(?:请|帮我)?(打开|开启|启用|关闭|关掉|停用)(?:语音|整点)报时(?:吧)?$")
P_SOURCE_SWITCH = re.compile(
    r"^(?:请|帮我)?切换(?:到|为|成)?(QQ音乐|qq音乐|网易云?音乐|酷我音乐|本地音乐|NAS音乐|nas音乐)(?:吧)?$"
    r"|^(?:请|帮我)?(?:把)?(?:音源|音乐源)(?:切|换)(?:成|到|为)?(QQ|qq|网易云?|酷我|本地)(?:吧)?$"
)
P_NEWS_NEXT = re.compile(r"^(?:请|帮我|给我)?(?:下一条(?:新闻)?|换一条新闻)(?:吧)?$")
P_NEWS_PREV = re.compile(r"^(?:请|帮我|给我)?(?:上一条(?:新闻)?|前一条新闻)(?:吧)?$")
P_NEWS_PLAY = re.compile(r"^(?:帮我|给我)?(?:播放|播报|听|来点)(.{0,8}?)(?:新闻热点|热点新闻|今日新闻|最新新闻|新闻)$|^(?:新闻热点|热点新闻|今日新闻|最新新闻)$")
P_RADIO_STATION = re.compile(r"^(?:帮我|给我|请)?(?:打开|收听|播放|放|听)(?:一下)?(中国之声|经济之声|音乐之声|文艺之声)(?:电台|广播)?(?:吧)?$|^(中国之声|经济之声|音乐之声|文艺之声)$")
P_FM_GENERIC = re.compile(r"^(?:帮我|给我|请)?(?:打开|收听|播放|放|听)(?:一下)?(?:蜻蜓(?:FM|fm)?|网络电台|电台|广播|收音机|FM|fm)(?:节目)?(?:吧)?$")
P_FM_STATION = re.compile(
    r"^(?:帮我|给我|请)?(?:打开|收听|播放|播|放|听)(?:一下)?(?:蜻蜓(?:FM|fm|电台)?的?)?\s*(.{2,20}?(?:广播|电台|之声|(?:交通|新闻|音乐|经济|文艺|都市|体育|生活|旅游|综合|资讯|戏曲|农村|健康)台)|.{0,14}?(?:[Ff][Mm]|调频)\s*[0-9.]{2,6})(?:频道|节目|台|广播)?(?:吧)?$"
    r"|^(?:[Ff][Mm]|调频)\s*([0-9.]{2,6})$"
)

P_TIME = re.compile(r"^(?:请问)?(?:现在)?(?:几点了|现在几点|现在时间|几点钟)(?:啊|呀|了|吗)?$")
P_SLEEP_CANCEL = re.compile(r"^(?:请|帮我)?(?:取消|关闭|清除)(?:睡眠)?定时(?:吧)?$")
P_SLEEP_SET = re.compile(
    rf"^(?:请|帮我)?([{NUM_CHARS}]{{1,3}})(?:个)?(分钟|小时)(?:之|以)?后(?:关闭|停止|停播|关机|睡眠|休息|定时)(?:播放)?(?:吧)?$"
    rf"|^(?:请|帮我)?定时([{NUM_CHARS}]{{1,3}})(?:个)?(分钟|小时)(?:吧)?$"
)

P_REMIND_REL_MIN = re.compile(rf"(?:([{NUM_CHARS}]{{1,3}})分钟|半(?:个)?小时)(?:之|以)?后提醒我?(.*)")
P_REMIND_REL_HR = re.compile(rf"([{NUM_CHARS}]{{1,3}})(?:个)?小时(?:之|以)?后提醒我?(.*)")
P_REMIND_TIME_FIRST = re.compile(rf"(上午|中午|下午|晚上)?([{NUM_CHARS}]{{1,2}})[点:：](半|[{NUM_CHARS}]{{1,2}})?分?(?:钟)?(?:的)?(?:闹钟|提醒我?)(.*)")
P_REMIND_VERB_FIRST = re.compile(rf"(?:提醒我?|定一个闹钟|设一个闹钟|设置闹钟|设闹钟)\s*(上午|中午|下午|晚上)?([{NUM_CHARS}]{{1,2}})[点:：](半|[{NUM_CHARS}]{{1,2}})?分?(?:钟)?(.*)")

P_SMART_HOME_HINT = re.compile(
    r"客厅|卧室|主卧|次卧|儿童房|厨房|卫生间|厕所|浴室|阳台|书房|餐厅|玄关|走廊|"
    r"室内|屋里|屋内|家里|家中|房间|房里|楼上|楼下|全屋|阁楼|车库|地下室|"
    r"空调|风扇|窗帘|电视|插座|开关|台灯|吸顶灯|吊灯|扫地|加湿|净化|温湿度"
)
P_SMART_HOME_VERB = re.compile(r"打开|开启|关闭|关掉|调|设|温度|气温|湿度|温湿度|几度|多少度|冷不冷|热不热|状态")

P_SPEAKER_LIGHT = re.compile(
    r"夜灯|氛围灯|音箱灯|灯效|灯光|彩灯|呼吸灯|彩虹灯|流光|跑马灯|极光|律动|"
    r"^(?:把|将)?灯(?:打开|开启|关闭|关掉|关了|熄灭)$|"
    r"^(?:打开|开启|关闭|关掉|熄灭)灯$|"
    r"^(?:打开|开启|关闭|关掉|熄灭)?(?:开|关)灯$"
)
P_LIGHT_BRIGHTNESS = re.compile(rf"(?:夜灯|灯光|氛围灯|灯)?亮度.{{0,4}}?([{NUM_CHARS}]{{1,4}})%?")
P_WEATHER = re.compile(r"(?:天气|气温|预报|下雨|下雪|带伞|几度|多少度|冷不冷|热不热|(?:今天|明天|后天|现在|最近|室外|外面).*温度)")
P_NON_WEATHER_TEMP = re.compile(r"人体|体温|水温|显卡|CPU|处理器|电脑|电池|空调|冰箱|烤箱|发烧|摄氏|华氏")
P_WEATHER_META_EXCLUDE = re.compile(r"是什么|什么是|什么叫|什么意思|为什么|为啥|原理|区别|介绍|科普|怎么形成|怎么预测")

P_ONLINE_RANDOM = re.compile(
    rf"^(?:请|帮我|给我)?(?:随机|随便)?(?:播放|播|放|来|听)?(?:几首|一批|([{NUM_CHARS}]{{1,2}})首)?(?:在线(?:音乐|歌曲)|没听过的(?:歌|歌曲|音乐)?|推荐(?:歌曲|音乐)?)(?:吧)?$"
    rf"|^(?:换一批|来点没听过的|来点新歌|随机播放在线音乐|随机放([{NUM_CHARS}]{{1,2}})首歌?)(?:吧)?$"
)
P_PLAY_ARTIST = re.compile(
    rf"^(?:请|帮我|给我)?(?:我要|我想)?(?:播放|播|放|来|听|连播)(?:(几|[{NUM_CHARS}]{{1,2}})首)?\s*([\u4e00-\u9fa5A-Za-z0-9·]{{2,14}})(?:的歌|的歌曲|的音乐|的热门歌曲|热门歌曲)(?:吧)?$"
    rf"|^(?:请|帮我|给我)?(?:我要|我想)?(?:来|放|播|听)(几|[{NUM_CHARS}]{{1,2}})首\s*([\u4e00-\u9fa5A-Za-z0-9·]{{2,14}})(?:吧)?$"
)
P_MUSIC_RANDOM = re.compile(
    r"^(?:随机|随便|随).{0,4}(?:播|放|听|来)|^唱[个首]歌|^来(?:点|首|一首)?(?:音乐|歌曲)|"
    r"^播放(?:音乐|歌曲)|^(?:来|放)首?[个]?歌(?:曲)?$|^点歌$|^放歌$"
)
P_MUSIC_QUERY_EXPLICIT = re.compile(
    r"^(?:我想听|我要听|我想唱|我要唱|我想放|我要放|给我放|帮我放|请放|给我点|帮我点|请点|点歌|点播|放一下|播放|播一首|播首|放一首|放首|来一首|来首|点一首|点首|唱一首|唱首|唱个)(.{1,25}?)(?:这首歌|的歌|的歌声|的歌曲|的音乐|歌曲|音乐|专辑)?$"
)
P_MUSIC_QUERY_WITH_SUFFIX = re.compile(r"^(?:放|来|听|唱)(.{1,25}?)(?:这首歌|的歌|的歌声|的歌曲|的音乐|歌曲|音乐|专辑)$")
P_MUSIC_LISTEN_SHORT = re.compile(r"^听(.{1,12})$")
P_LISTEN_NOT_MUSIC = re.compile(r"^(?:说|起来|见|到|懂|不懂|不清|我说|你|他|她|讲|课|写)")
P_MUSIC_NOUN = re.compile(r"^([\u4e00-\u9fa5A-Za-z0-9 ]{2,12}?)(?:的)?(?:歌|歌曲|音乐)$")
P_NON_MUSIC = re.compile(
    r"故事|笑话|段子|新闻|天气|古诗|诗歌|百科|怎么|为什么|为啥|是什么|什么是|什么叫|什么意思|是谁|谁是|有哪些|有什么|多少|哪里|在哪|如何|原理|区别|介绍|科普|吗$|呢$|么$"
)
META_QUESTION_RE = re.compile(
    r"是什么|什么是|什么叫|什么意思|为什么|为啥|怎么回事|怎么用|怎么办|怎么设置|怎么开启|怎么打开|怎么关闭|怎样|如何|"
    r"原理|区别|含义|解释|介绍|科普|是不是|能不能|可不可以|有没有|有哪些|有什么|谁是|是谁|哪个|多少|多大|多高|多长|多远|"
    r"吗$|呢$|么$"
)
P_BOOK_CMD = re.compile(
    r"^听书.*"
    r"|^(?:请|帮我|给我)?(?:我想听|想听|播放|播一下|播|放一下|放|听一下|听|来一本|来一集|来一个|来一段|来个|查一下|搜一下|找一下|查|搜|找).*(?:有声书|喜马拉雅)"
    r"|^(?:请|帮我|给我)?(?:我想听|想听|播放|播一下|播|放一下|放|听一下|听|来一本|来一集|来一个|来一段|来个|查一下|搜一下|找一下|查|搜|找).{0,24}(?:故事|评书|相声)(?:吧|啊|呀|哦)?$"
)
P_BOOK_CREATE_EXCLUDE = re.compile(r"你讲|给我讲|帮我讲|讲个|讲一个|讲一段|编个|编一个|编一段|写个|写一个|写一段")
P_PROG_ADD = re.compile(r"(?:收藏|加入|添加到)(?:这本|这个|当前)?(?:有声书|书|节目)|加入我的节目|收藏本节目")
P_PROG_REMOVE = re.compile(r"(?:取消收藏|移出|移除)(?:这本|这个|当前)?(?:有声书|书|节目)|(?:移出|移除)我的节目")
P_PROG_PLAY = re.compile(r"^(?:请|帮我|给我)?(?:打开|播放|播|放|听)?(?:一下)?我的节目(?:吧)?$|^(?:请|帮我|给我)?(?:播放|放|听)(?:一下)?收藏的?(?:有声书|节目|书)(?:吧)?$")
P_BOOK_RESUME_LAST = re.compile(r"^(?:请|帮我|给我)?(?:继续|接着|恢复|续播)(?:收?听)(?:一下)?(?:上次(?:那本|的书)?|刚才(?:那本|的书)?|那本(?:有声)?书|有声书)(?:吧)?$")
P_BOOK_RESUME_NAME = re.compile(r"^(?:请|帮我|给我)?(?:继续|接着|续播)(?:收?听)(.{2,24}?)(?:吧)?$")
P_LLM_CMD = re.compile(r"^\s*\[CMD:([a-zA-Z_]+)(?:\|([^\]]*))?\]")

COLOR_HEX = {
    "红": "#FF3B30",
    "橙": "#FF9500",
    "黄": "#FFCC00",
    "绿": "#34C759",
    "青": "#32ADE6",
    "蓝": "#007AFF",
    "紫": "#AF52DE",
    "粉": "#FF2D55",
    "暖": "#FFB74D",
    "白": "#FFFFFF",
}

_CN_DIGIT = {"零": 0, "一": 1, "二": 2, "两": 2, "三": 3, "四": 4, "五": 5, "六": 6, "七": 7, "八": 8, "九": 9}


def normalize(raw: str) -> str:
    if not raw:
        return ""
    return re.sub(r"[\s，。！？；,!?~]+|(?<!\d)\.|(?<=\d)\.(?!\d)", "", raw.strip())


def is_meta_question(t: str) -> bool:
    return bool(META_QUESTION_RE.search(t or ""))


def allows_llm_device_command(raw_text: str) -> bool:
    t = normalize(raw_text)
    return bool(t) and not is_meta_question(t)


def parse_cn_or_int(s: Optional[str], default: int = -1) -> int:
    if not s:
        return default
    t = s.strip()
    if not t:
        return default
    if t.isdigit():
        try:
            return int(t)
        except Exception:
            return default
    if t == "半":
        return 30
    if t == "一百":
        return 100
    if "十" in t:
        idx = t.index("十")
        tens = 1 if idx == 0 else _CN_DIGIT.get(t[idx - 1], -1)
        ones = _CN_DIGIT.get(t[idx + 1], -1) if idx + 1 < len(t) else 0
        if tens < 0 or ones < 0:
            return default
        return tens * 10 + ones
    if len(t) == 1:
        return _CN_DIGIT.get(t[0], default)
    return default


def _clean_md(t: str) -> str:
    return re.sub(r"[*#`>\[\]]+", "", t or "").strip()


def _res(route: str, typ: str, action: str = "", query: str = "",
         text: str = "", args: Optional[Dict[str, Any]] = None, continue_chat: bool = False) -> Dict[str, Any]:
    d: Dict[str, Any] = {
        "route": route,
        "type": typ,
        "action": action,
        "query": query,
        "text": text,
        "args": args or {},
        "continue_chat": continue_chat,
        "source": "rule",
    }
    return d


def _hub_op(op: str, args: Optional[Dict[str, Any]] = None, reply: str = "") -> Dict[str, Any]:
    return _res("HUB_OP", "hub_op", action=op, text=reply, args=args)


def _bool_op(op: str, on: bool, reply: str) -> Dict[str, Any]:
    return _hub_op(op, {"on": bool(on)}, reply)


def _action(act: str, reply: str = "", args: Optional[Dict[str, Any]] = None) -> Dict[str, Any]:
    return _res("LOCAL_ACTION", "action", action=act, text=reply, args=args)


def _match_sleep(t: str) -> Optional[Dict[str, Any]]:
    if P_SLEEP_CANCEL.search(t):
        return _res("SLEEP_TIMER", "sleep_timer", action="sleep.timer.set",
                    text="已取消睡眠定时", args={"minutes": 0})
    m = P_SLEEP_SET.search(t)
    if not m:
        return None
    num_str = m.group(1) if m.group(1) is not None else m.group(3)
    unit = m.group(2) if m.group(2) is not None else m.group(4)
    val = 30 if num_str == "半" else parse_cn_or_int(num_str, -1)
    if val <= 0:
        return None
    mins = val * 60 if (unit == "小时" and num_str != "半") else val
    mins = min(480, mins)
    return _res("SLEEP_TIMER", "sleep_timer", action="sleep.timer.set",
                text=f"好的，{mins}分钟后停止播放", args={"minutes": mins})


def _clean_label(s: Optional[str]) -> str:
    return re.sub(r"^[的去来要]+", "", s or "").strip()


def _build_alarm(h: int, mm: int, label: str) -> Dict[str, Any]:
    lbl = label or "语音提醒"
    msg = f"好的，{h}点{mm:02d}分" + (f"提醒你{label}" if label else "提醒你")
    return _res("ALARM_ADD", "alarm_add", action="add", text=msg,
                args={"hour": h, "minute": mm, "repeat": "once", "label": lbl})


def _parse_clock_alarm(ampm: Optional[str], h_raw: str, m_raw: Optional[str],
                       label: str, now: datetime.datetime) -> Optional[Dict[str, Any]]:
    h = parse_cn_or_int(h_raw, -1)
    mm = 30 if m_raw == "半" else (parse_cn_or_int(m_raw, -1) if m_raw else 0)
    if not (0 <= h <= 23 and 0 <= mm <= 59):
        return None
    if ampm in ("下午", "晚上") and h < 12:
        h += 12
    elif not ampm:
        cur_min = now.hour * 60 + now.minute
        if h <= 12 and (h * 60 + mm) <= cur_min + 1 and (h + 12) < 24:
            h += 12
    return _build_alarm(h, mm, label)


def _match_alarm(t: str, now: datetime.datetime) -> Optional[Dict[str, Any]]:
    m1 = P_REMIND_REL_MIN.search(t)
    if m1:
        raw = m1.group(1)
        mins = 30 if (not raw or raw == "半") else parse_cn_or_int(raw, -1)
        if 0 < mins <= 1440:
            tgt = (now + datetime.timedelta(minutes=mins)).replace(second=0, microsecond=0)
            return _build_alarm(tgt.hour, tgt.minute, _clean_label(m1.group(2)))
    m2 = P_REMIND_REL_HR.search(t)
    if m2:
        hrs = parse_cn_or_int(m2.group(1), -1)
        if 0 < hrs <= 24:
            tgt = (now + datetime.timedelta(hours=hrs)).replace(second=0, microsecond=0)
            return _build_alarm(tgt.hour, tgt.minute, _clean_label(m2.group(2)))
    m3 = P_REMIND_TIME_FIRST.search(t)
    if m3:
        return _parse_clock_alarm(m3.group(1), m3.group(2), m3.group(3), _clean_label(m3.group(4)), now)
    m4 = P_REMIND_VERB_FIRST.search(t)
    if m4:
        return _parse_clock_alarm(m4.group(1), m4.group(2), m4.group(3), _clean_label(m4.group(4)), now)
    return None


def _match_seek(t: str) -> Optional[Dict[str, Any]]:
    mr = P_SEEK_REL.search(t)
    if mr:
        fwd = mr.group(1) == "快进"
        num = parse_cn_or_int(mr.group(2), -1)
        unit = mr.group(3)
        if num > 0:
            if unit.startswith("秒"):
                delta = num * 1000
            else:
                delta = 30000 if mr.group(2) == "半" else num * 60000
            if not fwd:
                delta = -delta
            return _hub_op("player.seek", {"delta_ms": delta}, "已快进" if fwd else "已快退")
    ma = P_SEEK_ABS.search(t)
    if ma:
        val = parse_cn_or_int(ma.group(1), -1)
        unit = ma.group(2)
        sec = parse_cn_or_int(ma.group(3), 0) if ma.group(3) else 0
        if val >= 0:
            base_ms = val * 3600000 if unit == "小时" else (30000 if ma.group(1) == "半" else val * 60000)
            ms = base_ms + max(0, sec) * 1000
            return _hub_op("player.seek", {"position_ms": ms}, "好的，已跳转播放位置")
    return None


def _match_source_switch(t: str) -> Optional[Dict[str, Any]]:
    m = P_SOURCE_SWITCH.search(t)
    if not m:
        return None
    raw = (m.group(1) or m.group(2) or "").lower()
    if "qq" in raw:
        src = "qq"
    elif "网易" in raw:
        src = "netease"
    elif "酷我" in raw:
        src = "kuwo"
    elif "本地" in raw or "nas" in raw:
        src = "navidrome"
    else:
        return None
    return _hub_op("music.source.switch", {"source": src}, "")


def _match_system_and_media(t: str) -> Optional[Dict[str, Any]]:
    want_off = any(k in t for k in ("关", "停", "取消", "禁用", "退出"))
    want_on = any(k in t for k in ("开", "启", "打开", "启用"))

    if "我喜欢的歌" in t or t == "喜欢的歌":
        return _hub_op("music.special.play", {"kind": "liked"}, "正在播放我喜欢的歌")
    if any(k in t for k in ("取消收藏", "移出收藏", "移除收藏")):
        return _res("FAV_CURRENT", "fav_current", action="remove", text="已从收藏中移除")
    if any(k in t for k in ("播放我的收藏", "播放收藏", "放收藏", "听收藏")) or t == "我的收藏":
        return _hub_op("fav.play", None, "正在播放你的收藏歌单")
    if any(k in t for k in ("收藏这首歌", "收藏当前", "喜欢这首歌")) or t in ("收藏", "加收藏"):
        return _res("FAV_CURRENT", "fav_current", action="add", text="已收藏当前歌曲")

    if "单曲循环" in t:
        return _hub_op("player.mode.set", {"mode": 3}, "已切换为单曲循环")
    if "顺序播放" in t or "列表循环" in t:
        return _hub_op("player.mode.set", {"mode": 2}, "已切换为顺序播放")
    if any(k in t for k in ("随机模式", "随机循环", "切换随机")):
        return _hub_op("player.mode.set", {"mode": 1}, "已切换为随机播放模式")

    if (want_on or want_off) and ("低音增强" in t or "重低音" in t):
        return _bool_op("sound.bass.enable", not want_off, "已关闭低音增强" if want_off else "已开启低音增强")
    if (want_on or want_off) and ("响度增强" in t or "响度" in t):
        return _bool_op("sound.loudness.enable", not want_off, "已关闭响度增强" if want_off else "已开启响度增强")
    if (want_on or want_off) and "均衡器" in t:
        return _bool_op("sound.eq.enable", not want_off, "已关闭均衡器" if want_off else "已开启均衡器")
    if "音效" in t and (want_on or any(k in t for k in ("切", "换", "设", "调"))):
        for p in ("流行", "摇滚", "爵士", "古典", "民谣", "舞曲", "重金属", "人声", "正常", "默认"):
            if p in t:
                return _hub_op("sound.eq.preset", {"preset": p}, f"已切换为{p}音效")

    if "蓝牙" in t and (want_on or want_off):
        return _bool_op("bt.enable", not want_off, "已关闭蓝牙" if want_off else "已开启蓝牙")
    if (want_on or want_off) and ("妙播" in t or "miplay" in t.lower()):
        return _bool_op("cast.miplay.open", not want_off, "已关闭小米妙播" if want_off else "已开启小米妙播")
    if (want_on or want_off) and "dlna" in t.lower():
        return _bool_op("cast.dlna", not want_off, "已关闭 DLNA 投屏" if want_off else "已开启 DLNA 投屏")
    if (want_on or want_off) and ("airplay" in t.lower() or "隔空播放" in t):
        return _bool_op("cast.airplay", not want_off, "已关闭 AirPlay 投屏" if want_off else "已开启 AirPlay 投屏")

    if "定时" not in t and "电脑" not in t and "手机" not in t and re.match(
            r"^(?:请|帮我|让音箱|把音箱)?(?:进入|开启|打开|开始)休眠(?:模式)?$|^休眠$", t):
        return _bool_op("voice.dormant.toggle", True, "好的，音箱即将进入休眠")
    if re.match(r"^(?:请|帮我|让音箱|把音箱)?(?:退出|关闭|结束)休眠(?:模式)?$", t):
        return _bool_op("voice.dormant.toggle", False, "已退出休眠模式")
    if any(k in t for k in ("关闭麦克风", "禁用麦克风", "关掉麦克风")):
        return _hub_op("voice.mic.set", {"enabled": False}, "已关闭麦克风拾音")

    if any(k in t for k in ("音色", "发音人", "声音")):
        sp, label = None, ""
        if "萱萱" in t or "甜美" in t:
            sp, label = "SWEET", "萱萱"
        elif "小雯" in t or "女声" in t:
            sp, label = "FEMALE", "小雯"
        elif "糖糖" in t or "童声" in t:
            sp, label = "CHILDREN", "糖糖"
        elif "玲玲" in t:
            sp, label = "LZL", "玲玲"
        elif "小峰" in t or "男声" in t:
            sp, label = "MALE", "小峰"
        elif "天天" in t:
            sp, label = "TIANTIAN", "天天"
        if sp and any(k in t for k in ("切", "换", "用", "设")):
            return _hub_op("voice.speaker.set", {"speaker": sp}, f"已切换到{label}音色")

    if any(k in t for k in ("召唤小爱", "打开小爱", "唤醒小爱")) or t == "小爱同学":
        return _res("XIAOAI", "xiaoai", action="wake")
    return None


def _match_special_music(t: str) -> Optional[Dict[str, Any]]:
    if "每日推荐" in t:
        return _hub_op("music.special.play", {"kind": "daily"}, "正在播放每日推荐")
    if "私人fm" in t.lower() or "个性电台" in t:
        return _hub_op("music.special.play", {"kind": "fm"}, "正在播放私人FM")
    for rd in ("私人雷达", "新歌雷达", "时光雷达", "宝藏雷达", "乐迷雷达", "华语私人定制", "神秘雷达"):
        if rd in t:
            return _hub_op("music.special.play", {"kind": "radar", "q": rd}, f"正在播放{rd}")
    if "播客" in t:
        kw = re.sub(r"^(?:我想听|请播|播放|放|听|打开|搜)?(?:网易)?播客", "", t).strip()
        return _hub_op("music.special.play", {"kind": "podcast", "q": kw}, "正在为你查找网易播客")
    clean_radio = re.sub(r"^(?:我想听|请播|播放|放|听|来个|打开)", "", t).strip()
    if clean_radio.endswith("电台") and 3 <= len(clean_radio) <= 10:
        return _hub_op("music.special.play", {"kind": "radio", "q": clean_radio}, f"正在播放{clean_radio}")
    return None


def _match_night_light(t: str) -> Dict[str, Any]:
    args: Dict[str, Any] = {}
    if any(k in t for k in ("关", "停", "取消", "退出", "熄灭")):
        args["enabled"] = False
        return _res("LIGHT", "light", action="light.night.set", text="好的，已关闭纯夜灯模式", args=args)
    args["enabled"] = True
    if any(k in t for k in ("底部", "下面", "底座", "底灯")):
        args["part"] = "bottom"
    elif any(k in t for k in ("顶部", "上面", "顶灯")):
        args["part"] = "top"
    elif "全部" in t or "上下" in t:
        args["part"] = "both"
    mb = P_LIGHT_BRIGHTNESS.search(t)
    if mb:
        val = parse_cn_or_int(mb.group(1), -1)
        if 0 <= val <= 100:
            args["brightness"] = val
    elif "调亮" in t or "亮一点" in t:
        args["brightness"] = 65
    elif "调暗" in t or "暗一点" in t:
        args["brightness"] = 18

    if "暖白" in t:
        args["color"] = "#FFF0D4"
    elif "暖黄" in t:
        args["color"] = "#FFB84D"
    elif "暖橙" in t:
        args["color"] = "#FF8C1A"
    else:
        for k, hx in COLOR_HEX.items():
            if k in t:
                args["color"] = hx
                break
    return _res("LIGHT", "light", action="light.night.set", text="好的，已开启纯夜灯模式", args=args)


def _match_light(t: str) -> Optional[Dict[str, Any]]:
    if "夜灯" in t:
        return _match_night_light(t)
    if any(k in t for k in ("关灯", "关闭", "关掉", "熄灭")):
        return _res("LIGHT", "light", action="light.power", text="好的，已关闭氛围灯", args={"on": False})
    mb = P_LIGHT_BRIGHTNESS.search(t)
    if mb:
        val = parse_cn_or_int(mb.group(1), -1)
        if 0 <= val <= 100:
            return _res("LIGHT", "light", action="light.brightness", text=f"已将灯光亮度调到{val}%", args={"value": val})
    if "调亮" in t or "亮一点" in t:
        return _res("LIGHT", "light", action="light.brightness", text="已调亮灯光", args={"value": 90})
    if "调暗" in t or "暗一点" in t:
        return _res("LIGHT", "light", action="light.brightness", text="已调暗灯光", args={"value": 25})
    if "快一点" in t or "加速" in t:
        return _res("LIGHT", "light", action="light.speed", text="已调快灯效速度", args={"value": 85})
    if "慢一点" in t or "减速" in t:
        return _res("LIGHT", "light", action="light.speed", text="已调慢灯效速度", args={"value": 20})

    want_demo = any(k in t for k in (
        "展示", "演示", "给我看", "看看", "亮一下", "闪一下", "灯光秀", "操控灯光"
    ))
    eff, eff_name = None, ""
    if "彩虹" in t or "七彩" in t:
        eff, eff_name = "rainbow", "彩虹流光"
    elif "呼吸" in t:
        eff, eff_name = "breath", "呼吸灯"
    elif "跑马" in t or "流光" in t:
        eff, eff_name = "marquee", "流光效果"
    elif "极光" in t:
        eff, eff_name = "aurora", "极光效果"
    elif "律动" in t:
        eff, eff_name = "spectrum", "音乐律动"
    if eff:
        if want_demo:
            return _res("LIGHT", "light", action="light.demo", text=f"好的，这就为你展示{eff_name}",
                        args={"effect": eff, "durationMs": 10000})
        return _res("LIGHT", "light", action="light.effect", text=f"好的，已切换为{eff_name}", args={"effect": eff})

    for k, hx in COLOR_HEX.items():
        if k in t:
            if want_demo:
                return _res("LIGHT", "light", action="light.demo", text=f"好的，这就为你展示{k}色灯光",
                            args={"effect": "solid", "color": hx, "durationMs": 10000})
            return _res("LIGHT", "light", action="light.effect", text=f"好的，氛围灯已切换为{k}色",
                        args={"effect": "solid", "color": hx})
    if want_demo:
        return _res("LIGHT", "light", action="light.demo", text="好的，这就为你展示一段彩虹灯光",
                    args={"effect": "rainbow", "durationMs": 10000})
    if any(k in t for k in ("开灯", "打开", "开启")):
        return _res("LIGHT", "light", action="light.power", text="好的，已开启氛围灯", args={"on": True})
    return None


def _match_weather(t: str) -> Dict[str, Any]:
    day_offset = 2 if "后天" in t else (1 if ("明天" in t or "明日" in t) else 0)
    city = re.sub(r"^(?:请问|帮我|给我|查一下|查询|查看|看看|我想知道|想问|今天|今日|明天|明日|后天|现在|最近|这几天)+", "", t)
    city = re.sub(r"(?:今天|今日|明天|明日|后天|现在|最近|这几天)?(?:的)?(?:天气|气温|温度|预报|下雨|下雪|带伞|几度).*$", "", city)
    city = re.sub(r"(?:怎么样|如何|好不好|会吗|吗|呢|啊|呀|吧|市|省|县|区)+$", "", city).strip()
    if len(city) > 8:
        city = ""
    return _res("WEATHER", "weather", action="weather", query=city,
                args={"city": city, "dayOffset": day_offset})


def _clean_music_query(raw: str) -> str:
    q = re.sub(r"^(?:个|首|一首|点|一下|个歌|歌)+", "", (raw or "").strip())
    q = re.sub(r"(?:吧|啊|呀|嘛|哦|呗|听听|一下)+$", "", q)
    return q.strip()


def _is_generic_music(q: str) -> bool:
    return q in ("", "音乐", "歌曲", "歌", "歌声", "个歌", "首歌", "点歌", "音乐吧")


def _is_generic_artist(artist: str) -> bool:
    if _is_generic_music(artist) or artist in ("新歌", "老歌", "热门", "随机", "好听的歌"):
        return True
    return any(k in artist for k in ("收藏", "喜欢", "播客", "节目", "电台", "广播", "新闻", "故事"))


def _match_music(t: str) -> Optional[Dict[str, Any]]:
    if P_NON_MUSIC.search(t):
        return None
    m_or = P_ONLINE_RANDOM.search(t)
    if m_or:
        raw_n = m_or.group(1) if m_or.group(1) is not None else m_or.group(2)
        cnt = 12 if not raw_n else max(1, min(20, parse_cn_or_int(raw_n, 12)))
        return _hub_op("music.random", {"count": cnt, "onlineOnly": True}, "")
    m_pa = P_PLAY_ARTIST.search(t)
    if m_pa:
        cnt_raw = m_pa.group(1) if m_pa.group(1) is not None else m_pa.group(3)
        artist = (m_pa.group(2) if m_pa.group(2) is not None else m_pa.group(4) or "").strip()
        if artist and not _is_generic_artist(artist):
            cnt = 6 if cnt_raw == "几" else (max(1, min(20, parse_cn_or_int(cnt_raw, 12))) if cnt_raw else 12)
            return _hub_op("music.play.artist", {"artist": artist, "count": cnt}, "")
    if P_MUSIC_RANDOM.search(t):
        return _res("MUSIC", "music", query="")
    for pat in (P_MUSIC_QUERY_EXPLICIT, P_MUSIC_QUERY_WITH_SUFFIX):
        m = pat.search(t)
        if m:
            q = _clean_music_query(m.group(1))
            if _is_generic_music(q):
                q = ""
            return _res("MUSIC", "music", query=q)
    ml = P_MUSIC_LISTEN_SHORT.search(t)
    if ml:
        tail = ml.group(1).strip()
        if not P_LISTEN_NOT_MUSIC.search(tail):
            q = _clean_music_query(tail)
            if q and not _is_generic_music(q):
                return _res("MUSIC", "music", query=q)
    mn = P_MUSIC_NOUN.search(t)
    if mn:
        q = _clean_music_query(mn.group(1))
        if q and not _is_generic_music(q):
            return _res("MUSIC", "music", query=q)
    return None


def decide(raw_text: str, has_ha: bool = False, has_weather: bool = True,
           now: Optional[datetime.datetime] = None) -> Optional[Dict[str, Any]]:
    """匹配音箱本地全部意图规则；未命中返回 None（交由 HA / 大模型兜底）。"""
    t = normalize(raw_text)
    if not t:
        return None
    cur_now = now or datetime.datetime.now()

    sleep = _match_sleep(t)
    if sleep:
        return sleep

    alarm = _match_alarm(t, cur_now)
    if alarm:
        return alarm

    if P_TIME.search(t):
        return _res("REPLY", "reply", text=f"现在是{cur_now.hour}点{cur_now.minute:02d}分")

    if P_PLAYER_INFO.search(t):
        return _hub_op("player.info", None, "")

    meta_q = is_meta_question(t)
    has_room = bool(P_SMART_HOME_HINT.search(t))

    if not meta_q:
        if P_EXIT_1.search(t) or P_EXIT_2.search(t):
            return _action("exit_chat", "好的，有需要随时叫我")
        if P_ALARM_DISMISS.search(t):
            return _action("alarm_dismiss", "闹钟已关闭")
        if P_STOP.search(t):
            return _action("stop", "已停止播放")
        if P_PAUSE.search(t):
            return _action("pause", "已暂停播放")
        if P_RESUME.search(t):
            return _action("resume", "已恢复播放")
        if P_NEXT.search(t):
            return _action("next", "已切换到下一首")
        if P_PREV.search(t):
            return _action("prev", "已切换到上一首")

        mav = P_ALARM_VOL.search(t)
        if mav:
            num_raw, dir_raw = mav.group(1), mav.group(2)
            pct, rep = -1, ""
            if num_raw:
                v = parse_cn_or_int(num_raw, -1)
                if 0 <= v <= 100:
                    pct = v
                    rep = "已将闹钟音量设为跟随当前音量" if v == 0 else f"已将闹钟音量设为{v}%"
            elif dir_raw:
                up = any(k in dir_raw for k in ("大", "高", "增"))
                pct = 85 if up else 35
                rep = "已调高闹钟独立音量" if up else "已调低闹钟独立音量"
            if pct >= 0:
                return _hub_op("cfg.set", {"key": "alarm.volume", "value": pct}, rep)

        if P_VOL_UP.search(t):
            return _action("volume_up", "音量已调大")
        if P_VOL_DOWN.search(t):
            return _action("volume_down", "音量已调小")
        mv = P_SET_VOL.search(t)
        if mv:
            raw_v = mv.group(1) if mv.group(1) is not None else mv.group(2)
            pct = parse_cn_or_int(raw_v, -1)
            if 0 <= pct <= 100:
                return _action("set_volume", f"好的，音量已调到{pct}%", {"volume": pct})

        sk = _match_seek(t)
        if sk:
            return sk

        mtr = P_TIME_REPORT.search(t)
        if mtr:
            en = ("开" in mtr.group(1) or "启" in mtr.group(1))
            return _hub_op("voice.timeReport.set", {"enabled": en},
                           "已开启语音报时" if en else "已关闭语音报时")

        sw = _match_source_switch(t)
        if sw:
            return sw

        if P_PROG_REMOVE.search(t):
            return _hub_op("prog.remove", {"current": True}, "已从我的节目中移除")
        if P_PROG_ADD.search(t):
            return _hub_op("prog.add", {"current": True}, "已收藏到我的节目")
        if P_PROG_PLAY.search(t):
            return _hub_op("prog.play", None, "正在播放我的节目")
        if P_BOOK_RESUME_LAST.search(t):
            return _hub_op("book.play", {"resume": True}, "正在为你续播上次的有声书")
        mbr = P_BOOK_RESUME_NAME.search(t)
        if mbr:
            tail = (mbr.group(1) or "").strip()
            if tail and not re.search(r"(?:歌|歌曲|音乐|广播|电台|FM|fm|新闻|雷达|漫游|播客|节目)", tail):
                return _hub_op("book.play", {"resume": True, "q": tail}, f"正在为你续播{tail}")
        if P_BOOK_CMD.search(t) and not P_BOOK_CREATE_EXCLUDE.search(t):
            return _res("BOOK", "book", query=raw_text.strip(), text="正在为你查找喜马拉雅有声书")

        if P_NEWS_NEXT.search(t):
            return _hub_op("news.next", None, "")
        if P_NEWS_PREV.search(t):
            return _hub_op("news.prev", None, "")

        mrad = P_RADIO_STATION.search(t)
        if mrad:
            st = (mrad.group(1) or mrad.group(2) or "").strip()
            return _hub_op("radio.play", {"q": st}, f"正在播放{st}")
        if not any(k in t for k in ("播客", "私人", "个性电台")):
            if P_FM_GENERIC.search(t):
                return _hub_op("radio.play", {"q": ""}, "正在为你打开网络电台")
            mfm = P_FM_STATION.search(t)
            if mfm:
                st = (mfm.group(1) or (f"FM{mfm.group(2).strip()}" if mfm.group(2) else "")).strip()
                if st:
                    return _hub_op("radio.play", {"q": st}, f"正在为你搜台并播放{st}")

        mnews = P_NEWS_PLAY.search(t)
        if mnews:
            topic = (mnews.group(1) or "").strip() if mnews.lastindex else ""
            return _hub_op("news.play", {"topic": topic or "热点"}, "")

        sys_res = _match_system_and_media(t)
        if sys_res:
            return sys_res
        sp_music = _match_special_music(t)
        if sp_music:
            return sp_music
        if not has_room and P_SPEAKER_LIGHT.search(t):
            lt = _match_light(t)
            if lt:
                return lt

    if has_ha and has_room and P_SMART_HOME_VERB.search(t):
        return _res("HOME_ASSISTANT", "home_assistant", query=raw_text.strip(), continue_chat=True)

    if has_weather and not has_room and P_WEATHER.search(t) and not P_NON_WEATHER_TEMP.search(t) and not P_WEATHER_META_EXCLUDE.search(t):
        return _match_weather(t)

    if not meta_q:
        mus = _match_music(t)
        if mus:
            return mus

    return None


def parse_llm_command(reply: str, raw_question: str = "") -> Dict[str, Any]:
    """解析大模型回答首部的 [CMD:...] 指令标签并清理正文 Markdown。"""
    cleaned = _clean_md(reply)
    if raw_question and not allows_llm_device_command(raw_question):
        return {"command": None, "clean_reply": cleaned}
    m = P_LLM_CMD.search(reply or "")
    if not m:
        return {"command": None, "clean_reply": cleaned}
    cmd = (m.group(1) or "").strip().lower()
    arg = (m.group(2) or "").strip()
    spoken = _clean_md((reply[:m.start()] + reply[m.end():]))

    parsed: Optional[Dict[str, Any]] = None
    if cmd == "music":
        parsed = _res("MUSIC", "music", query=arg, text=spoken)
    elif cmd == "book" and arg:
        parsed = _res("BOOK", "book", query=arg, text=spoken)
    elif cmd in ("pause", "resume", "next", "prev", "stop"):
        parsed = _action(cmd, spoken)
    elif cmd == "volume":
        v = parse_cn_or_int(arg, -1)
        if 0 <= v <= 100:
            parsed = _action("set_volume", spoken, {"volume": v})
    elif cmd == "sleep":
        mins = parse_cn_or_int(arg, -1)
        if 0 <= mins <= 480:
            parsed = _res("SLEEP_TIMER", "sleep_timer", action="sleep.timer.set",
                          text=spoken, args={"minutes": mins})
    elif cmd == "light":
        if arg.lower() in ("off", "on"):
            parsed = _res("LIGHT", "light", action="light.power", text=spoken, args={"on": arg.lower() == "on"})
        else:
            eff = "rainbow" if (not arg or arg.lower() == "demo") else arg.lower()
            parsed = _res("LIGHT", "light", action="light.demo", text=spoken,
                          args={"effect": eff, "durationMs": 10000})
    elif cmd == "fav":
        if arg == "play":
            parsed = _hub_op("fav.play", None, spoken)
        elif arg == "remove":
            parsed = _res("FAV_CURRENT", "fav_current", action="remove", text=spoken)
        else:
            parsed = _res("FAV_CURRENT", "fav_current", action="add", text=spoken)
    elif cmd == "playmode":
        mode = parse_cn_or_int(arg, 0)
        if 1 <= mode <= 3:
            parsed = _hub_op("player.mode.set", {"mode": mode}, spoken)
    elif cmd == "bt":
        parsed = _bool_op("bt.enable", arg.lower() != "off", spoken)

    return {"command": parsed, "clean_reply": spoken or cleaned}
