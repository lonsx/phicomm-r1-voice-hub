package com.r1.devcfg;

import org.json.JSONObject;

import java.util.Calendar;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 端侧统一意图决策器（Intent Router）。
 *
 * <p>在 ASR 得到文本后、送往云端大模型或外部网关前，按确定性优先级做本地分流：
 *   1. 退出连续对话 / 停止响铃闹钟
 *   2. 本机快指令：播放控制（暂停/继续/上一首/下一首/停止）、音量调节（大/小/百分比）
 *   3. 查时间、睡眠定时、本地闹钟/提醒
 *   4. 在线有声书（喜马拉雅）
 *   5. 音箱氛围灯（规避含房间名/家居设备的智能家居指令）
 *   6. 智能家居（仅在已配置 HA 且命中家居词汇时优先直连 HA）
 *   7. 点歌（随机播放 / 歌手歌名解析，排除故事/笑话/诗词等非音乐文本）
 *   8. 兜底交给容器网关 /nlu 或免网关直连 AI 大模型（并支持解析模型返回的 [CMD:...] 动作标签）</p>
 */
final class IntentRouter {

    enum Route {
        LOCAL_ACTION,
        HUB_OP,
        FAV_CURRENT,
        XIAOAI,
        LIGHT,
        MUSIC,
        BOOK,
        WEATHER,
        SLEEP_TIMER,
        ALARM_ADD,
        REPLY,
        HOME_ASSISTANT,
        FALLBACK
    }

    static final class Decision {
        final Route route;
        final String action;
        final String query;
        final String reply;
        final JSONObject args;
        final boolean continueChat;

        Decision(Route route, String action, String query, String reply,
                 JSONObject args, boolean continueChat) {
            this.route = route;
            this.action = action == null ? "" : action;
            this.query = query == null ? "" : query;
            this.reply = reply == null ? "" : reply;
            this.args = args == null ? new JSONObject() : args;
            this.continueChat = continueChat;
        }
    }

    static final class LlmCommandResult {
        final Decision command;
        final String cleanReply;

        LlmCommandResult(Decision command, String cleanReply) {
            this.command = command;
            this.cleanReply = cleanReply == null ? "" : cleanReply;
        }
    }

    private static final String NUM_CHARS = "\\d零一二两三四五六七八九十百半";

    private static final Pattern P_EXIT_1 = Pattern.compile("^(?:请|我要|好了)?(?:退出|退下)(?!(?:播放|音乐|歌|休眠)).{0,3}$");
    private static final Pattern P_EXIT_2 = Pattern.compile("^(?:请|我要|好了)?(?:结束|退出)(?:对话|聊天)(?:吧)?$|^(?:再见|拜拜|闭嘴)$|^没(?:有)?叫你.{0,3}$");

    private static final Pattern P_ALARM_DISMISS = Pattern.compile("^(?:请|帮我|给我)?(?:关闭|停止|取消|关掉)闹钟(?:吧)?$|^别响了$");
    private static final Pattern P_STOP = Pattern.compile("^(?:请|帮我|给我|把(?:当前)?(?:音乐|歌|歌曲))?(?:退出|停止|关闭|结束)播放(?:音乐|歌曲|吧|了)?$|^停止(?:吧)?$|^别唱了$|^闭声$");
    private static final Pattern P_PAUSE = Pattern.compile("^(?:请|帮我|给我|先)?(?:把(?:当前)?(?:音乐|歌|歌曲|播放))?暂停(?:播放|音乐|歌曲|一下|吧|了)?$|^暂停(?:播放|音乐|歌曲|一下|吧)?$");
    private static final Pattern P_RESUME = Pattern.compile("^(?:请|帮我|给我)?(?:继续|恢复).{0,2}(?:播放|播)(?:音乐|歌曲|吧)?$|^继续(?:播|播放|吧)?$");
    private static final Pattern P_NEXT = Pattern.compile("^(?:请|帮我|给我|播放|放|换|切|来)?(?:下一首|换一首|下一曲|切歌|切一首)(?:吧|歌)?$");
    private static final Pattern P_PREV = Pattern.compile("^(?:请|帮我|给我|播放|放|换|切|来)?(?:上一首|前一首|上一曲|回到上一首)(?:吧|歌)?$");

    private static final Pattern P_ALARM_VOL = Pattern.compile(
            "^(?:请|帮我|给我|把)?闹钟(?:的)?(?:音量|声音)(?:调[到成至]|设[为定到]?|[到成至])?(\\d{1,3}|[一二两三四五六七八九十百]{1,4})%?$"
                    + "|^(?:请|帮我|给我|把)?闹钟(?:的)?(?:音量|声音).{0,2}(调大|放大|增大|升高|大一点|大点|调小|放小|减小|调低|降低|小一点|小点|低一点|低点).*$");
    private static final Pattern P_SET_VOL = Pattern.compile("^(?:请|帮我|给我|把)?(?:音量|声音)(?:调[到成至]|设[为定到]?|[到成至])(\\d{1,3}|[一二两三四五六七八九十百]{1,4})%?$|^(?:把)?(?:音量|声音)(\\d{1,3})%?$");
    private static final Pattern P_VOL_UP = Pattern.compile(
            "^(?:请|帮我|给我|把)?(?:音量|声音)(?:调大|放大|增大|加大|调高|提高|加高|拉高|增高|升高|大一点|大点|高一点|高点)(?:一点|一些|点|吧)?$"
                    + "|^(?:请|帮我|给我)?(?:增大|调大|放大|加大|调高|提高|加高|拉高|增高|升高)(?:一点|一些)?音量(?:一点|一些|点|吧)?$"
                    + "|^(?:声音大一点|声音大点|声音高一点|声音高点|大声一点|大声点|大点声|音量大点|音量高点|音量大|音量高|声音大|声音高)(?:吧)?$");
    private static final Pattern P_VOL_DOWN = Pattern.compile(
            "^(?:请|帮我|给我|把)?(?:音量|声音)(?:调小|放小|减小|调低|降低|压低|放低|减弱|小一点|小点|低一点|低点)(?:一点|一些|点|吧)?$"
                    + "|^(?:请|帮我|给我)?(?:减小|调小|放小|调低|降低|压低|放低|减弱)(?:一点|一些)?音量(?:一点|一些|点|吧)?$"
                    + "|^(?:声音小一点|声音小点|声音低一点|声音低点|小声一点|小声点|小点声|音量小点|音量低点|音量小|音量低|声音小|声音低)(?:吧)?$");
    private static final Pattern P_SEEK_REL = Pattern.compile("^(?:请|帮我|把(?:当前)?(?:音乐|歌))?(快进|快退)([" + NUM_CHARS + "]{1,3})(?:个)?(分钟|分|秒钟|秒)(?:吧)?$");
    private static final Pattern P_SEEK_ABS = Pattern.compile("^(?:请|帮我)?(?:从|跳到|定位到)([" + NUM_CHARS + "]{1,3})(?:个)?(分钟|分|小时)(?:([" + NUM_CHARS + "]{1,2})秒)?(?:开始)?(?:播放|听)?(?:吧)?$");
    private static final Pattern P_PLAYER_INFO = Pattern.compile(
            "^(?:请|请问|帮我|给我)?(?:查询|查看|查一下)(?:当前|现在)?(?:正在)?(?:播放|放|播)?(?:的)?(?:歌曲|歌|曲子|信息|内容)?$"
                    + "|^(?:请|请问)?(?:播放信息|当前(?:正在)?播放(?:的)?(?:歌曲|歌|曲子|音乐|信息))$"
                    + "|^(?:请问)?(?:当前|现在)(?:正在)?(?:播放|放|播)(?:的)?(?:是)?(?:什么|啥|哪首)?(?:歌|歌曲|曲子)?(?:啊|呀|呢|吗)?$"
                    + "|^(?:请问)?(?:正在)?(?:播放|放|播)(?:的)?(?:是)(?:什么|啥|哪首)(?:歌|歌曲|曲子)?(?:啊|呀|呢|吗)?$"
                    + "|^(?:请问)?正在(?:播放|放|播)(?:的)?(?:什么|啥|哪首)(?:歌|歌曲|曲子)(?:啊|呀|呢|吗)?$"
                    + "|^(?:请问)?这(?:首)?(?:歌)?(?:是)?(?:什么|啥|哪首)(?:歌|歌曲|曲子)?(?:啊|呀|呢|吗)?$"
                    + "|^(?:请问)?(?:这首歌)?(?:是)?(?:叫什么|歌名是什么|谁唱的|歌手是谁)(?:啊|呀|呢|吗)?$"
                    + "|^谁唱的(?:啊|呀|呢|吗)?$");
    private static final Pattern P_TIME_REPORT = Pattern.compile("^(?:请|帮我)?(打开|开启|启用|关闭|关掉|停用)(?:语音|整点)报时(?:吧)?$");
    private static final Pattern P_SOURCE_SWITCH = Pattern.compile("^(?:请|帮我)?切换(?:到|为|成)?(QQ音乐|qq音乐|网易云?音乐|酷我音乐|本地音乐|NAS音乐|nas音乐)(?:吧)?$|^(?:请|帮我)?(?:把)?(?:音源|音乐源)(?:切|换)(?:成|到|为)?(QQ|qq|网易云?|酷我|本地)(?:吧)?$");
    private static final Pattern P_NEWS_NEXT = Pattern.compile("^(?:请|帮我|给我)?(?:下一条(?:新闻)?|换一条新闻)(?:吧)?$");
    private static final Pattern P_NEWS_PREV = Pattern.compile("^(?:请|帮我|给我)?(?:上一条(?:新闻)?|前一条新闻)(?:吧)?$");
    private static final Pattern P_NEWS_PLAY = Pattern.compile("^(?:帮我|给我)?(?:播放|播报|听|来点)(.{0,8}?)(?:新闻热点|热点新闻|今日新闻|最新新闻|新闻)$|^(?:新闻热点|热点新闻|今日新闻|最新新闻)$");
    private static final Pattern P_RADIO_STATION = Pattern.compile("^(?:帮我|给我|请)?(?:打开|收听|播放|放|听)(?:一下)?(中国之声|经济之声|音乐之声|文艺之声)(?:电台|广播)?(?:吧)?$|^(中国之声|经济之声|音乐之声|文艺之声)$");
    private static final Pattern P_FM_GENERIC = Pattern.compile(
            "^(?:帮我|给我|请)?(?:打开|收听|播放|放|听)(?:一下)?(?:蜻蜓(?:FM|fm)?|网络电台|电台|广播|收音机|FM|fm)(?:节目)?(?:吧)?$");
    private static final Pattern P_FM_STATION = Pattern.compile(
            "^(?:帮我|给我|请)?(?:打开|收听|播放|播|放|听)(?:一下)?(?:蜻蜓(?:FM|fm|电台)?的?)?\\s*(.{2,20}?(?:广播|电台|之声|(?:交通|新闻|音乐|经济|文艺|都市|体育|生活|旅游|综合|资讯|戏曲|农村|健康)台)|.{0,14}?(?:[Ff][Mm]|调频)\\s*[0-9.]{2,6})(?:频道|节目|台|广播)?(?:吧)?$"
                    + "|^(?:[Ff][Mm]|调频)\\s*([0-9.]{2,6})$");

    private static final Pattern P_TIME = Pattern.compile("^(?:请问)?(?:现在)?(?:几点了|现在几点|现在时间|几点钟)(?:啊|呀|了|吗)?$");

    private static final Pattern P_SLEEP_CANCEL = Pattern.compile("^(?:请|帮我)?(?:取消|关闭|清除)(?:睡眠)?定时(?:吧)?$");
    private static final Pattern P_SLEEP_SET = Pattern.compile(
            "^(?:请|帮我)?([" + NUM_CHARS + "]{1,3})(?:个)?(分钟|小时)(?:之|以)?后(?:关闭|停止|停播|关机|睡眠|休息|定时)(?:播放)?(?:吧)?$|"
                    + "^(?:请|帮我)?定时([" + NUM_CHARS + "]{1,3})(?:个)?(分钟|小时)(?:吧)?$");

    private static final Pattern P_REMIND_REL_MIN = Pattern.compile(
            "^(?:请|帮我|给我)?(?:(?:([" + NUM_CHARS + "]{1,2})(?:个)?小时([" + NUM_CHARS + "]{1,3})分钟)|([" + NUM_CHARS + "]{1,3})分钟|半(?:个)?小时)(?:之|以)?后提醒我?(.*)");
    private static final Pattern P_REMIND_REL_HR = Pattern.compile(
            "([" + NUM_CHARS + "]{1,3})(?:个)?小时(?:之|以)?后提醒我?(.*)");
    private static final Pattern P_REMIND_TIME_FIRST = Pattern.compile(
            "(上午|中午|下午|晚上)?([" + NUM_CHARS + "]{1,2})[点:：](半|[" + NUM_CHARS + "]{1,2})?分?(?:钟)?(?:的)?(?:闹钟|提醒我?)(.*)");
    private static final Pattern P_REMIND_VERB_FIRST = Pattern.compile(
            "(?:提醒我?|定一个闹钟|设一个闹钟|设置闹钟|设闹钟)\\s*(上午|中午|下午|晚上)?([" + NUM_CHARS + "]{1,2})[点:：](半|[" + NUM_CHARS + "]{1,2})?分?(?:钟)?(.*)");

    private static final Pattern P_SMART_HOME_HINT = Pattern.compile(
            "客厅|卧室|主卧|次卧|儿童房|厨房|卫生间|厕所|浴室|阳台|书房|餐厅|玄关|走廊|"
                    + "室内|屋里|屋内|家里|家中|房间|房里|楼上|楼下|全屋|阁楼|车库|地下室|"
                    + "空调|风扇|窗帘|电视|插座|开关|台灯|吸顶灯|吊灯|扫地|加湿|净化|温湿度");
    private static final Pattern P_SMART_HOME_VERB = Pattern.compile(
            "打开|开启|关闭|关掉|调|设|温度|气温|湿度|温湿度|几度|多少度|冷不冷|热不热|状态");

    private static final Pattern P_SPEAKER_LIGHT = Pattern.compile(
            "夜灯|氛围灯|音箱灯|灯效|灯光|彩灯|七彩|呼吸灯|彩虹灯|流光|跑马灯|极光|律动|"
                    + "^(?:把|将)?灯(?:打开|开启|关闭|关掉|关了|熄灭)$|"
                    + "^(?:打开|开启|关闭|关掉|熄灭)灯$|"
                    + "^(?:打开|开启|关闭|关掉|熄灭)?(?:开|关)灯$");
    private static final Pattern P_LIGHT_BRIGHTNESS = Pattern.compile("(?:夜灯|灯光|氛围灯|灯)?亮度.{0,4}?([" + NUM_CHARS + "]{1,4})%?");
    private static final Pattern P_WEATHER = Pattern.compile("(?:天气|气温|预报|下雨|下雪|带伞|几度|多少度|冷不冷|热不热|(?:今天|明天|后天|现在|最近|室外|外面).*温度)");
    private static final Pattern P_NON_WEATHER_TEMP = Pattern.compile("人体|体温|水温|显卡|CPU|处理器|电脑|电池|空调|冰箱|烤箱|发烧|摄氏|华氏");

    private static final Pattern P_ONLINE_RANDOM = Pattern.compile(
            "^(?:请|帮我|给我)?(?:随机|随便)?(?:播放|播|放|来|听)?(?:几首|一批|([" + NUM_CHARS + "]{1,2})首)?(?:在线(?:音乐|歌曲)|没听过的(?:歌|歌曲|音乐)?|推荐(?:歌曲|音乐)?)(?:吧)?$"
                    + "|^(?:换一批|来点没听过的|来点新歌|随机播放在线音乐|随机放([" + NUM_CHARS + "]{1,2})首歌?)(?:吧)?$");
    private static final Pattern P_PLAY_ARTIST = Pattern.compile(
            "^(?:请|帮我|给我)?(?:我要|我想)?(?:播放|播|放|来|听|连播)(?:(几|[" + NUM_CHARS + "]{1,2})首)?\\s*([\\u4e00-\\u9fa5A-Za-z0-9·]{2,14})(?:的歌|的歌曲|的音乐|的热门歌曲|热门歌曲)(?:吧)?$"
                    + "|^(?:请|帮我|给我)?(?:我要|我想)?(?:来|放|播|听)(几|[" + NUM_CHARS + "]{1,2})首\\s*([\\u4e00-\\u9fa5A-Za-z0-9·]{2,14})(?:吧)?$");
    private static final Pattern P_MUSIC_RANDOM = Pattern.compile(
            "^(?:随机|随便|随).{0,4}(?:播|放|听|来)|^唱[个首]歌|^来(?:点|首|一首)?(?:音乐|歌曲)|"
                    + "^播放(?:音乐|歌曲)|^(?:来|放)首?[个]?歌(?:曲)?$|^点歌$|^放歌$");
    private static final Pattern P_MUSIC_QUERY_EXPLICIT = Pattern.compile(
            "^(?:我想听|我要听|我想唱|我要唱|我想放|我要放|给我放|帮我放|请放|给我点|帮我点|请点|点歌|点播|放一下|播放|播一首|播首|放一首|放首|来一首|来首|点一首|点首|唱一首|唱首|唱个)(.{1,25}?)(?:这首歌|的歌|的歌声|的歌曲|的音乐|歌曲|音乐|专辑)?$");
    private static final Pattern P_MUSIC_QUERY_WITH_SUFFIX = Pattern.compile(
            "^(?:放|来|听|唱)(.{1,25}?)(?:这首歌|的歌|的歌声|的歌曲|的音乐|歌曲|音乐|专辑)$");
    private static final Pattern P_MUSIC_LISTEN_SHORT = Pattern.compile("^听(.{1,12})$");
    private static final Pattern P_LISTEN_NOT_MUSIC = Pattern.compile("^(?:说|起来|见|到|懂|不懂|不清|我说|你|他|她|讲|课|写)");
    private static final Pattern P_MUSIC_NOUN = Pattern.compile(
            "^([\\u4e00-\\u9fa5A-Za-z0-9 ]{2,12}?)(?:的)?(?:歌|歌曲|音乐)$");
    private static final Pattern P_NON_MUSIC = Pattern.compile(
            "故事|笑话|段子|新闻|天气|古诗|诗歌|百科|怎么|为什么|为啥|是什么|什么是|什么叫|什么意思|是谁|谁是|有哪些|有什么|多少|哪里|在哪|如何|原理|区别|介绍|科普|吗$|呢$|么$");
    private static final Pattern P_META_QUESTION = Pattern.compile(
            "是什么|什么是|什么叫|什么意思|为什么|为啥|怎么回事|怎么用|怎么办|怎么设置|怎么开启|怎么打开|怎么关闭|怎样|如何|"
                    + "原理|区别|含义|解释|介绍|科普|是不是|能不能|可不可以|有没有|有哪些|有什么|谁是|是谁|哪个|多少|多大|多高|多长|多远|"
                    + "吗$|呢$|么$");
    private static final Pattern P_BOOK_CMD = Pattern.compile(
            "^听书.*"
                    + "|^(?:请|帮我|给我)?(?:我想听|想听|播放|播一下|播|放一下|放|听一下|听|来一本|来一集|来一个|来一段|来个|查一下|搜一下|找一下|查|搜|找).*(?:有声书|喜马拉雅)"
                    + "|^(?:请|帮我|给我)?(?:我想听|想听|播放|播一下|播|放一下|放|听一下|听|来一本|来一集|来一个|来一段|来个|查一下|搜一下|找一下|查|搜|找).{0,24}(?:故事|评书|相声)(?:吧|啊|呀|哦)?$");
    private static final Pattern P_BOOK_CREATE_EXCLUDE = Pattern.compile(
            "你讲|给我讲|帮我讲|讲个|讲一个|讲一段|编个|编一个|编一段|写个|写一个|写一段");
    private static final Pattern P_PROG_ADD = Pattern.compile(
            "(?:收藏|加入|添加到)(?:这本|这个|当前)?(?:有声书|书|节目)|加入我的节目|收藏本节目");
    private static final Pattern P_PROG_REMOVE = Pattern.compile(
            "(?:取消收藏|移出|移除)(?:这本|这个|当前)?(?:有声书|书|节目)|(?:移出|移除)我的节目");
    private static final Pattern P_PROG_PLAY = Pattern.compile(
            "^(?:请|帮我|给我)?(?:打开|播放|播|放|听)?(?:一下)?我的节目(?:吧)?$|^(?:请|帮我|给我)?(?:播放|放|听)(?:一下)?收藏的?(?:有声书|节目|书)(?:吧)?$");
    private static final Pattern P_BOOK_RESUME_LAST = Pattern.compile(
            "^(?:请|帮我|给我)?(?:继续|接着|恢复|续播)(?:收?听)(?:一下)?(?:上次(?:那本|的书)?|刚才(?:那本|的书)?|那本(?:有声)?书|有声书)(?:吧)?$");
    private static final Pattern P_BOOK_RESUME_NAME = Pattern.compile(
            "^(?:请|帮我|给我)?(?:继续|接着|续播)(?:收?听)(.{2,24}?)(?:吧)?$");

    // 指令标签仅在回复最前面才视为可控动作（避免大模型正文科普 "[CMD:...]" 时误执行）
    private static final Pattern P_LLM_CMD = Pattern.compile("^\\s*\\[CMD:([a-zA-Z_]+)(?:\\|([^\\]]*))?\\]");

    private static final Map<String, String> COLOR_HEX = new LinkedHashMap<String, String>();
    static {
        COLOR_HEX.put("红", "#FF3B30");
        COLOR_HEX.put("橙", "#FF9500");
        COLOR_HEX.put("黄", "#FFCC00");
        COLOR_HEX.put("绿", "#34C759");
        COLOR_HEX.put("青", "#32ADE6");
        COLOR_HEX.put("蓝", "#007AFF");
        COLOR_HEX.put("紫", "#AF52DE");
        COLOR_HEX.put("粉", "#FF2D55");
        COLOR_HEX.put("暖", "#FFB74D");
        COLOR_HEX.put("白", "#FFFFFF");
    }

    private IntentRouter() { }

    static Decision decide(String rawText, boolean hasHaConfig) {
        return decideAt(rawText, hasHaConfig, false, Calendar.getInstance());
    }

    static Decision decide(String rawText, boolean hasHaConfig, boolean hasWeatherConfig) {
        return decideAt(rawText, hasHaConfig, hasWeatherConfig, Calendar.getInstance());
    }

    static Decision decideAt(String rawText, boolean hasHaConfig, Calendar now) {
        return decideAt(rawText, hasHaConfig, false, now);
    }

    private static final Pattern P_WEATHER_META_EXCLUDE = Pattern.compile("是什么|什么是|什么叫|什么意思|为什么|为啥|原理|区别|介绍|科普|怎么形成|怎么预测");

    private static boolean isMetaQuestion(String t) {
        return P_META_QUESTION.matcher(t).find();
    }

    /** 普通问答禁止大模型借 [CMD:...] 回流执行设备动作。 */
    static boolean allowsLlmDeviceCommand(String rawText) {
        String t = normalize(rawText);
        return !t.isEmpty() && !isMetaQuestion(t);
    }

    static Decision decideAt(String rawText, boolean hasHaConfig, boolean hasWeatherConfig, Calendar now) {
        String t = normalize(rawText);
        if (t.isEmpty()) {
            return new Decision(Route.FALLBACK, "", "", "", null, true);
        }

        // 1. 睡眠定时 / 闹钟提醒 / 查时间 / 播放信息（优先且形态明确）
        Decision sleep = matchSleepTimer(t);
        if (sleep != null) return sleep;

        Decision alarm = matchAlarm(t, now);
        if (alarm != null) return alarm;

        if (P_TIME.matcher(t).find()) {
            int h = now.get(Calendar.HOUR_OF_DAY);
            int m = now.get(Calendar.MINUTE);
            String minStr = m < 10 ? ("0" + m) : String.valueOf(m);
            return new Decision(Route.REPLY, "", "", "现在是" + h + "点" + minStr + "分", null, false);
        }

        if (P_PLAYER_INFO.matcher(t).find()) {
            return hubOp("player.info", null, "");
        }

        boolean metaQuestion = isMetaQuestion(t);
        boolean hasRoomOrAppliance = P_SMART_HOME_HINT.matcher(t).find();

        if (!metaQuestion) {
            // 2. 退出对话
            if (P_EXIT_1.matcher(t).find() || P_EXIT_2.matcher(t).find()) {
                return new Decision(Route.LOCAL_ACTION, "exit_chat", "", "好的，有需要随时叫我", null, false);
            }

            // 3. 闹钟关闭 / 播控 / 音量
            if (P_ALARM_DISMISS.matcher(t).find()) {
                return new Decision(Route.LOCAL_ACTION, "alarm_dismiss", "", "闹钟已关闭", null, false);
            }
            if (P_STOP.matcher(t).find()) {
                return new Decision(Route.LOCAL_ACTION, "stop", "", "已停止播放", null, false);
            }
            if (P_PAUSE.matcher(t).find()) {
                return new Decision(Route.LOCAL_ACTION, "pause", "", "已暂停播放", null, false);
            }
            if (P_RESUME.matcher(t).find()) {
                return new Decision(Route.LOCAL_ACTION, "resume", "", "已恢复播放", null, false);
            }
            if (P_NEXT.matcher(t).find()) {
                return new Decision(Route.LOCAL_ACTION, "next", "", "已切换到下一首", null, false);
            }
            if (P_PREV.matcher(t).find()) {
                return new Decision(Route.LOCAL_ACTION, "prev", "", "已切换到上一首", null, false);
            }

            Matcher mav = P_ALARM_VOL.matcher(t);
            if (mav.find()) {
                String numRaw = mav.group(1);
                String dirRaw = mav.group(2);
                int pct = -1;
                String reply = "";
                if (numRaw != null && !numRaw.isEmpty()) {
                    pct = parseCnOrInt(numRaw, -1);
                    if (pct >= 0 && pct <= 100) {
                        reply = pct == 0 ? "已将闹钟音量设为跟随当前音量" : "已将闹钟音量设为" + pct + "%";
                    } else {
                        pct = -1;
                    }
                } else if (dirRaw != null && !dirRaw.isEmpty()) {
                    boolean up = dirRaw.contains("大") || dirRaw.contains("高") || dirRaw.contains("增");
                    pct = up ? 85 : 35;
                    reply = up ? "已调高闹钟独立音量" : "已调低闹钟独立音量";
                }
                if (pct >= 0) {
                    JSONObject a = new JSONObject();
                    J.put(a, "key", "alarm.volume");
                    J.put(a, "value", Integer.valueOf(pct));
                    return hubOp("cfg.set", a, reply);
                }
            }

            if (P_VOL_UP.matcher(t).find()) {
                return new Decision(Route.LOCAL_ACTION, "volume_up", "", "音量已调大", null, false);
            }
            if (P_VOL_DOWN.matcher(t).find()) {
                return new Decision(Route.LOCAL_ACTION, "volume_down", "", "音量已调小", null, false);
            }
            Matcher mv = P_SET_VOL.matcher(t);
            if (mv.find()) {
                String rawVol = mv.group(1) != null ? mv.group(1) : mv.group(2);
                int pct = parseCnOrInt(rawVol, -1);
                if (pct >= 0 && pct <= 100) {
                    JSONObject args = new JSONObject();
                    J.put(args, "volume", Integer.valueOf(pct));
                    return new Decision(Route.LOCAL_ACTION, "set_volume", "", "好的，音量已调到" + pct + "%", args, false);
                }
            }

            Decision seek = matchSeek(t);
            if (seek != null) return seek;

            Matcher mtr = P_TIME_REPORT.matcher(t);
            if (mtr.find()) {
                String verb = mtr.group(1);
                boolean enable = verb.contains("开") || verb.contains("启");
                JSONObject a = new JSONObject();
                J.put(a, "enabled", Boolean.valueOf(enable));
                return hubOp("voice.timeReport.set", a, enable ? "已开启语音报时" : "已关闭语音报时");
            }
            Decision sw = matchSourceSwitch(t);
            if (sw != null) return sw;

            // 4. 在线有声书 / 我的节目收藏与按书续播（优先于歌曲收藏与普通点歌）
            if (P_PROG_REMOVE.matcher(t).find()) {
                JSONObject a = new JSONObject();
                J.put(a, "current", Boolean.TRUE);
                return hubOp("prog.remove", a, "已从我的节目中移除");
            }
            if (P_PROG_ADD.matcher(t).find()) {
                JSONObject a = new JSONObject();
                J.put(a, "current", Boolean.TRUE);
                return hubOp("prog.add", a, "已收藏到我的节目");
            }
            if (P_PROG_PLAY.matcher(t).find()) {
                return hubOp("prog.play", null, "正在播放我的节目");
            }
            if (P_BOOK_RESUME_LAST.matcher(t).find()) {
                JSONObject a = new JSONObject();
                J.put(a, "resume", Boolean.TRUE);
                return hubOp("book.play", a, "正在为你续播上次的有声书");
            }
            Matcher mbr = P_BOOK_RESUME_NAME.matcher(t);
            if (mbr.find()) {
                String tail = mbr.group(1) == null ? "" : mbr.group(1).trim();
                if (!tail.isEmpty() && !tail.matches(".*(?:歌|歌曲|音乐|广播|电台|FM|fm|新闻|雷达|漫游|播客|节目).*")) {
                    JSONObject a = new JSONObject();
                    J.put(a, "resume", Boolean.TRUE);
                    J.put(a, "q", tail);
                    return hubOp("book.play", a, "正在为你续播" + tail);
                }
            }
            if (P_BOOK_CMD.matcher(t).find() && !P_BOOK_CREATE_EXCLUDE.matcher(t).find()) {
                return new Decision(Route.BOOK, "", rawText.trim(), "正在为你查找喜马拉雅有声书", null, false);
            }

            // 4.5 新闻与广播电台（早于点歌，避免"播放科技新闻"等被点歌吞掉）
            if (P_NEWS_NEXT.matcher(t).find()) {
                return hubOp("news.next", null, "");
            }
            if (P_NEWS_PREV.matcher(t).find()) {
                return hubOp("news.prev", null, "");
            }
            Matcher mrad = P_RADIO_STATION.matcher(t);
            if (mrad.find()) {
                String st = mrad.group(1) != null ? mrad.group(1) : mrad.group(2);
                JSONObject a = new JSONObject();
                J.put(a, "q", st);
                return hubOp("radio.play", a, "正在播放" + st);
            }
            if (!t.contains("播客") && !t.contains("私人") && !t.contains("个性电台")) {
                if (P_FM_GENERIC.matcher(t).find()) {
                    JSONObject a = new JSONObject();
                    J.put(a, "q", "");
                    return hubOp("radio.play", a, "正在为你打开网络电台");
                }
                Matcher mfm = P_FM_STATION.matcher(t);
                if (mfm.find()) {
                    String st = mfm.group(1);
                    if (st == null || st.trim().isEmpty()) {
                        String freq = mfm.group(2);
                        st = freq == null ? "" : ("FM" + freq.trim());
                    }
                    st = st == null ? "" : st.trim();
                    if (!st.isEmpty()) {
                        JSONObject a = new JSONObject();
                        J.put(a, "q", st);
                        return hubOp("radio.play", a, "正在为你搜台并播放" + st);
                    }
                }
            }
            Matcher mnews = P_NEWS_PLAY.matcher(t);
            if (mnews.find()) {
                String topic = (mnews.groupCount() >= 1 && mnews.group(1) != null)
                        ? mnews.group(1).trim() : "";
                JSONObject a = new JSONObject();
                J.put(a, "topic", topic.isEmpty() ? "热点" : topic);
                return hubOp("news.play", a, "");
            }

            // 5. 收藏 / 播放模式 / 音效 / 蓝牙 / 投屏 / 休眠 / 音色 / 召唤小爱 / 雷达与播客
            Decision sys = matchSystemAndMedia(t);
            if (sys != null) return sys;

            Decision spMusic = matchSpecialMusic(t);
            if (spMusic != null) return spMusic;

            // 6. 音箱本机氛围灯（智能家居设备避让）
            if (!hasRoomOrAppliance && P_SPEAKER_LIGHT.matcher(t).find()) {
                Decision light = matchLight(t);
                if (light != null) return light;
            }
        }

        // 7. 智能家居直连 & 天气查询（允许"客厅温度多少"、"明天北京会下雨吗"等真实查询句）
        if (hasHaConfig && hasRoomOrAppliance && P_SMART_HOME_VERB.matcher(t).find()) {
            return new Decision(Route.HOME_ASSISTANT, "", rawText.trim(), "", null, true);
        }
        if (hasWeatherConfig && !hasRoomOrAppliance
                && P_WEATHER.matcher(t).find()
                && !P_NON_WEATHER_TEMP.matcher(t).find()
                && !P_WEATHER_META_EXCLUDE.matcher(t).find()) {
            Decision w = matchWeather(t);
            if (w != null) return w;
        }

        // 8. 点歌（仅非疑问句，避免"我想知道大模型是什么"被"我想"误吸）
        if (!metaQuestion) {
            Decision music = matchMusic(t);
            if (music != null) return music;
        }

        // 9. 兜底交给容器 /nlu 或免网关大模型
        return new Decision(Route.FALLBACK, "", rawText.trim(), "", null, true);
    }

    static String directAiRouterPromptSuffix() {
        return " 如果用户明确要求执行设备动作，可在回复最前面附带一个指令标签后再用简短口语确认："
                + "点歌用 [CMD:music|歌名或歌手]，听书用 [CMD:book|书名]，"
                + "收藏当前歌曲用 [CMD:fav|add] 或播收藏 [CMD:fav|play]，"
                + "播放模式用 [CMD:playmode|1随机/2顺序/3单曲]，"
                + "音效用 [CMD:sound|bass_on/bass_off/eq_on/eq_off/loud_on/loud_off/流行/摇滚/爵士/古典]，"
                + "蓝牙用 [CMD:bt|on/off]，投屏用 [CMD:cast|dlna_on/dlna_off/airplay_on/airplay_off/miplay_on/miplay_off]，"
                + "播控用 [CMD:pause]、[CMD:resume]、[CMD:next]、[CMD:prev]、[CMD:stop]，"
                + "调音量用 [CMD:volume|0到100]，睡眠定时用 [CMD:sleep|分钟数]，"
                + "音箱灯光用 [CMD:light|demo/rainbow/breath/aurora/marquee/spectrum/on/off]（其中 demo 与各种灯效会立即临时演示 10 秒后自动恢复原设置）。"
                + "如果用户要求展示/操控灯光，必须在回复最最开头输出 [CMD:light|...] 标签后再用简短口语说明；未输出标签时不要声称已经操控或展示了灯光。"
                + "普通问答与聊天不要输出任何 [CMD:...] 标签。";
    }

    static LlmCommandResult parseLlmCommand(String reply) {
        if (reply == null) return new LlmCommandResult(null, "");
        String cleaned = reply.replaceAll("[*#`>\\[\\]]+", "").trim();
        Matcher m = P_LLM_CMD.matcher(reply);
        if (!m.find()) {
            return new LlmCommandResult(null, cleaned);
        }
        String cmd = m.group(1) == null ? "" : m.group(1).trim().toLowerCase();
        String arg = m.group(2) == null ? "" : m.group(2).trim();
        String spoken = (reply.substring(0, m.start()) + reply.substring(m.end()))
                .replaceAll("[*#`>\\[\\]]+", "").trim();

        if ("music".equals(cmd)) {
            return new LlmCommandResult(new Decision(Route.MUSIC, "", arg, spoken, null, false), spoken);
        }
        if ("book".equals(cmd) && !arg.isEmpty()) {
            return new LlmCommandResult(new Decision(Route.BOOK, "", arg, spoken, null, false), spoken);
        }
        if ("pause".equals(cmd) || "resume".equals(cmd) || "next".equals(cmd)
                || "prev".equals(cmd) || "stop".equals(cmd)) {
            return new LlmCommandResult(new Decision(Route.LOCAL_ACTION, cmd, "", spoken, null, false), spoken);
        }
        if ("volume".equals(cmd)) {
            int v = parseCnOrInt(arg, -1);
            if (v >= 0 && v <= 100) {
                JSONObject a = new JSONObject();
                J.put(a, "volume", Integer.valueOf(v));
                return new LlmCommandResult(new Decision(Route.LOCAL_ACTION, "set_volume", "", spoken, a, false), spoken);
            }
        }
        if ("sleep".equals(cmd)) {
            int mins = parseCnOrInt(arg, -1);
            if (mins >= 0 && mins <= 480) {
                JSONObject a = new JSONObject();
                J.put(a, "minutes", Integer.valueOf(mins));
                return new LlmCommandResult(new Decision(Route.SLEEP_TIMER, "sleep.timer.set", "", spoken, a, false), spoken);
            }
        }
        if ("light".equals(cmd)) {
            JSONObject a = new JSONObject();
            String op;
            if ("off".equalsIgnoreCase(arg) || "on".equalsIgnoreCase(arg)) {
                op = "light.power";
                J.put(a, "on", Boolean.valueOf("on".equalsIgnoreCase(arg)));
            } else {
                op = "light.demo";
                String eff = (arg.isEmpty() || "demo".equalsIgnoreCase(arg)) ? "rainbow" : arg.toLowerCase();
                J.put(a, "effect", eff);
                J.put(a, "durationMs", Integer.valueOf(10000));
            }
            return new LlmCommandResult(new Decision(Route.LIGHT, op, "", spoken, a, false), spoken);
        }
        if ("fav".equals(cmd)) {
            if ("play".equalsIgnoreCase(arg)) return new LlmCommandResult(hubOp("fav.play", null, spoken), spoken);
            if ("remove".equalsIgnoreCase(arg)) return new LlmCommandResult(new Decision(Route.FAV_CURRENT, "remove", "", spoken, null, false), spoken);
            return new LlmCommandResult(new Decision(Route.FAV_CURRENT, "add", "", spoken, null, false), spoken);
        }
        if ("playmode".equals(cmd)) {
            int mode = parseCnOrInt(arg, 0);
            if (mode >= 1 && mode <= 3) {
                JSONObject a = new JSONObject();
                J.put(a, "mode", Integer.valueOf(mode));
                return new LlmCommandResult(hubOp("player.mode.set", a, spoken), spoken);
            }
        }
        if ("bt".equals(cmd)) {
            JSONObject a = new JSONObject();
            boolean off = "off".equalsIgnoreCase(arg) || "disable".equalsIgnoreCase(arg) || "false".equalsIgnoreCase(arg) || "0".equals(arg);
            J.put(a, "on", Boolean.valueOf(!off));
            return new LlmCommandResult(hubOp("bt.enable", a, spoken), spoken);
        }
        if ("sound".equals(cmd)) {
            Decision sd = soundCmdDecision(arg, spoken);
            if (sd != null) return new LlmCommandResult(sd, spoken);
        }
        if ("cast".equals(cmd)) {
            Decision cd = castCmdDecision(arg, spoken);
            if (cd != null) return new LlmCommandResult(cd, spoken);
        }
        return new LlmCommandResult(null, spoken.isEmpty() ? cleaned : spoken);
    }

    private static Decision hubOp(String op, JSONObject args, String reply) {
        return new Decision(Route.HUB_OP, op, "", reply, args, false);
    }

    private static Decision boolOp(String op, boolean on, String reply) {
        JSONObject a = new JSONObject();
        J.put(a, "on", Boolean.valueOf(on));
        return hubOp(op, a, reply);
    }

    private static Decision matchSystemAndMedia(String t) {
        String tVerb = t.replace("开关", "");
        boolean wantOff = tVerb.contains("关") || tVerb.contains("停") || tVerb.contains("取消") || tVerb.contains("禁用") || tVerb.contains("退出");
        boolean wantOn = tVerb.contains("开") || tVerb.contains("启") || tVerb.contains("打开") || tVerb.contains("启用");

        // 1. 收藏与播放收藏（先判「我喜欢的歌」，避免被本地收藏吞掉）
        if (t.contains("我喜欢的歌") || "喜欢的歌".equals(t)) {
            JSONObject a = new JSONObject();
            J.put(a, "kind", "liked");
            return hubOp("music.special.play", a, "正在播放我喜欢的歌");
        }
        if (t.contains("取消收藏") || t.contains("移出收藏") || t.contains("移除收藏")) {
            return new Decision(Route.FAV_CURRENT, "remove", "", "已从收藏中移除", null, false);
        }
        if (t.contains("播放我的收藏") || t.contains("播放收藏") || t.contains("放收藏") || t.contains("听收藏") || "我的收藏".equals(t)) {
            return hubOp("fav.play", null, "正在播放你的收藏歌单");
        }
        if (t.contains("收藏这首歌") || t.contains("收藏当前") || t.contains("喜欢这首歌") || "收藏".equals(t) || "加收藏".equals(t)) {
            return new Decision(Route.FAV_CURRENT, "add", "", "已收藏当前歌曲", null, false);
        }

        // 2. 播放模式（1=随机 2=顺序 3=单曲）
        if (t.contains("单曲循环")) {
            JSONObject a = new JSONObject(); J.put(a, "mode", Integer.valueOf(3));
            return hubOp("player.mode.set", a, "已切换为单曲循环");
        }
        if (t.contains("顺序播放") || t.contains("列表循环")) {
            JSONObject a = new JSONObject(); J.put(a, "mode", Integer.valueOf(2));
            return hubOp("player.mode.set", a, "已切换为顺序播放");
        }
        if (t.contains("随机模式") || t.contains("随机循环") || t.contains("切换随机")) {
            JSONObject a = new JSONObject(); J.put(a, "mode", Integer.valueOf(1));
            return hubOp("player.mode.set", a, "已切换为随机播放模式");
        }

        // 3. 音效（低音 / 响度 / 均衡器 / 预设，需明确动作词）
        if ((wantOn || wantOff) && (t.contains("低音增强") || t.contains("重低音"))) {
            return boolOp("sound.bass.enable", !wantOff, wantOff ? "已关闭低音增强" : "已开启低音增强");
        }
        if ((wantOn || wantOff) && (t.contains("响度增强") || t.contains("响度"))) {
            return boolOp("sound.loudness.enable", !wantOff, wantOff ? "已关闭响度增强" : "已开启响度增强");
        }
        if ((wantOn || wantOff) && t.contains("均衡器")) {
            return boolOp("sound.eq.enable", !wantOff, wantOff ? "已关闭均衡器" : "已开启均衡器");
        }
        if (t.contains("音效") && (wantOn || t.contains("切") || t.contains("换") || t.contains("设") || t.contains("调"))) {
            String[] presets = {"流行", "摇滚", "爵士", "古典", "民谣", "舞曲", "重金属", "人声", "正常", "默认"};
            for (int i = 0; i < presets.length; i++) {
                if (t.contains(presets[i])) {
                    JSONObject a = new JSONObject();
                    J.put(a, "preset", presets[i]);
                    return hubOp("sound.eq.preset", a, "已切换为" + presets[i] + "音效");
                }
            }
        }

        // 4. 蓝牙 / 投屏（DLNA / AirPlay / 小米妙播，需明确开关动词）
        if (t.contains("蓝牙") && (wantOn || wantOff)) {
            return boolOp("bt.enable", !wantOff, wantOff ? "已关闭蓝牙" : "已开启蓝牙");
        }
        if ((wantOn || wantOff) && (t.contains("妙播") || t.toLowerCase().contains("miplay"))) {
            return boolOp("cast.miplay.open", !wantOff, wantOff ? "已关闭小米妙播" : "已开启小米妙播");
        }
        if ((wantOn || wantOff) && t.toLowerCase().contains("dlna")) {
            return boolOp("cast.dlna", !wantOff, wantOff ? "已关闭 DLNA 投屏" : "已开启 DLNA 投屏");
        }
        if ((wantOn || wantOff) && (t.toLowerCase().contains("airplay") || t.contains("隔空播放"))) {
            return boolOp("cast.airplay", !wantOff, wantOff ? "已关闭 AirPlay 投屏" : "已开启 AirPlay 投屏");
        }

        // 5. 休眠 / 麦克风 / 音色 / 小爱同学
        if (!t.contains("定时") && !t.contains("电脑") && !t.contains("手机")
                && t.matches("^(?:请|帮我|让音箱|把音箱)?(?:进入|开启|打开|开始)休眠(?:模式)?$|^休眠$")) {
            return boolOp("voice.dormant.toggle", true, "好的，音箱即将进入休眠");
        }
        if (t.matches("^(?:请|帮我|让音箱|把音箱)?(?:退出|关闭|结束)休眠(?:模式)?$")) {
            return boolOp("voice.dormant.toggle", false, "已退出休眠模式");
        }
        if ((t.contains("关闭麦克风") || t.contains("禁用麦克风") || t.contains("关掉麦克风"))) {
            JSONObject a = new JSONObject(); J.put(a, "enabled", Boolean.FALSE);
            return hubOp("voice.mic.set", a, "已关闭麦克风拾音");
        }
        if (t.contains("音色") || t.contains("发音人") || t.contains("声音")) {
            String sp = null; String label = "";
            if (t.contains("萱萱") || t.contains("甜美")) { sp = "SWEET"; label = "萱萱"; }
            else if (t.contains("小雯") || t.contains("女声")) { sp = "FEMALE"; label = "小雯"; }
            else if (t.contains("糖糖") || t.contains("童声")) { sp = "CHILDREN"; label = "糖糖"; }
            else if (t.contains("玲玲")) { sp = "LZL"; label = "玲玲"; }
            else if (t.contains("小峰") || t.contains("男声")) { sp = "MALE"; label = "小峰"; }
            else if (t.contains("天天")) { sp = "TIANTIAN"; label = "天天"; }
            if (sp != null && (t.contains("切") || t.contains("换") || t.contains("用") || t.contains("设"))) {
                JSONObject a = new JSONObject(); J.put(a, "speaker", sp);
                return hubOp("voice.speaker.set", a, "已切换到" + label + "音色");
            }
        }
        if (t.contains("召唤小爱") || t.contains("打开小爱") || t.contains("唤醒小爱") || "小爱同学".equals(t)) {
            return new Decision(Route.XIAOAI, "wake", "", "", null, false);
        }
        return null;
    }

    private static Decision soundCmdDecision(String arg, String spoken) {
        if ("bass_on".equals(arg)) return boolOp("sound.bass.enable", true, spoken);
        if ("bass_off".equals(arg)) return boolOp("sound.bass.enable", false, spoken);
        if ("loud_on".equals(arg)) return boolOp("sound.loudness.enable", true, spoken);
        if ("loud_off".equals(arg)) return boolOp("sound.loudness.enable", false, spoken);
        if ("eq_on".equals(arg)) return boolOp("sound.eq.enable", true, spoken);
        if ("eq_off".equals(arg)) return boolOp("sound.eq.enable", false, spoken);
        if (!arg.isEmpty()) {
            JSONObject a = new JSONObject(); J.put(a, "preset", arg);
            return hubOp("sound.eq.preset", a, spoken);
        }
        return null;
    }

    private static Decision castCmdDecision(String arg, String spoken) {
        if ("dlna_on".equals(arg)) return boolOp("cast.dlna", true, spoken);
        if ("dlna_off".equals(arg)) return boolOp("cast.dlna", false, spoken);
        if ("airplay_on".equals(arg)) return boolOp("cast.airplay", true, spoken);
        if ("airplay_off".equals(arg)) return boolOp("cast.airplay", false, spoken);
        if ("miplay_on".equals(arg)) return boolOp("cast.miplay.open", true, spoken);
        if ("miplay_off".equals(arg)) return boolOp("cast.miplay.open", false, spoken);
        return null;
    }

    private static Decision matchSleepTimer(String t) {
        if (P_SLEEP_CANCEL.matcher(t).find()) {
            JSONObject args = new JSONObject();
            J.put(args, "minutes", Integer.valueOf(0));
            return new Decision(Route.SLEEP_TIMER, "sleep.timer.set", "", "已取消睡眠定时", args, false);
        }
        Matcher m = P_SLEEP_SET.matcher(t);
        if (!m.find()) return null;
        String numStr = m.group(1) != null ? m.group(1) : m.group(3);
        String unit = m.group(2) != null ? m.group(2) : m.group(4);
        int val = "半".equals(numStr) ? 30 : parseCnOrInt(numStr, -1);
        if (val <= 0) return null;
        if ("半".equals(numStr) && "分钟".equals(unit)) val = 1;
        int minutes = ("小时".equals(unit) && !"半".equals(numStr)) ? val * 60 : val;
        if (minutes > 480) minutes = 480;
        JSONObject args = new JSONObject();
        J.put(args, "minutes", Integer.valueOf(minutes));
        return new Decision(Route.SLEEP_TIMER, "sleep.timer.set", "",
                "好的，" + minutes + "分钟后停止播放", args, false);
    }

    private static Decision matchAlarm(String t, Calendar now) {
        Matcher m1 = P_REMIND_REL_MIN.matcher(t);
        if (m1.find()) {
            int mins;
            String gHr = m1.group(1);
            String gHrMin = m1.group(2);
            String gMin = m1.group(3);
            if (gHr != null && gHrMin != null) {
                int h = parseCnOrInt(gHr, -1);
                int m = "半".equals(gHrMin) ? 30 : parseCnOrInt(gHrMin, -1);
                mins = (h >= 0 && m >= 0) ? (h * 60 + m) : -1;
            } else {
                mins = (gMin == null || "半".equals(gMin)) ? 30 : parseCnOrInt(gMin, -1);
            }
            if (mins > 0 && mins <= 1440) {
                Calendar target = (Calendar) now.clone();
                target.add(Calendar.MINUTE, mins);
                String label = cleanLabel(m1.group(4));
                return buildAlarmDecision(target.get(Calendar.HOUR_OF_DAY), target.get(Calendar.MINUTE), label);
            }
        }
        Matcher m2 = P_REMIND_REL_HR.matcher(t);
        if (m2.find()) {
            int hrs = parseCnOrInt(m2.group(1), -1);
            if (hrs > 0 && hrs <= 24) {
                Calendar target = (Calendar) now.clone();
                target.add(Calendar.HOUR_OF_DAY, hrs);
                String label = cleanLabel(m2.group(2));
                return buildAlarmDecision(target.get(Calendar.HOUR_OF_DAY), target.get(Calendar.MINUTE), label);
            }
        }
        Matcher m3 = P_REMIND_TIME_FIRST.matcher(t);
        if (m3.find()) {
            return parseClockAlarm(m3.group(1), m3.group(2), m3.group(3), cleanLabel(m3.group(4)), now);
        }
        Matcher m4 = P_REMIND_VERB_FIRST.matcher(t);
        if (m4.find()) {
            return parseClockAlarm(m4.group(1), m4.group(2), m4.group(3), cleanLabel(m4.group(4)), now);
        }
        return null;
    }

    private static Decision parseClockAlarm(String ampm, String hRaw, String mRaw, String label, Calendar now) {
        int h = parseCnOrInt(hRaw, -1);
        int mm = 0;
        if ("半".equals(mRaw)) mm = 30;
        else if (mRaw != null && !mRaw.isEmpty()) mm = parseCnOrInt(mRaw, -1);
        if (h < 0 || h > 23 || mm < 0 || mm > 59) return null;

        if ("晚上".equals(ampm) && h == 12) {
            h = 0;
        } else if (("下午".equals(ampm) || "晚上".equals(ampm)) && h < 12) {
            h += 12;
        } else if ("中午".equals(ampm) && h >= 1 && h <= 10) {
            h += 12;
        } else if (ampm == null || ampm.isEmpty()) {
            int curMin = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE);
            if (h <= 12 && (h * 60 + mm) <= curMin + 1 && ((h + 12) < 24)) {
                h += 12;
            }
        }
        return buildAlarmDecision(h, mm, label);
    }

    private static Decision buildAlarmDecision(int h, int mm, String label) {
        String mmStr = mm < 10 ? ("0" + mm) : String.valueOf(mm);
        JSONObject args = new JSONObject();
        J.put(args, "hour", Integer.valueOf(h));
        J.put(args, "minute", Integer.valueOf(mm));
        J.put(args, "repeat", "once");
        J.put(args, "label", label.isEmpty() ? "语音提醒" : label);
        String msg = "好的，" + h + "点" + mmStr + "分" + (label.isEmpty() ? "提醒你" : ("提醒你" + label));
        return new Decision(Route.ALARM_ADD, "add", "", msg, args, false);
    }

    private static Decision matchLight(String t) {
        if (t.contains("夜灯")) {
            return matchNightLight(t);
        }
        if (t.contains("关灯") || t.contains("关闭") || t.contains("关掉") || t.contains("熄灭")) {
            JSONObject args = new JSONObject();
            J.put(args, "on", Boolean.FALSE);
            return new Decision(Route.LIGHT, "light.power", "", "好的，已关闭氛围灯", args, false);
        }
        if (t.contains("调亮") || t.contains("亮一点")) {
            JSONObject args = new JSONObject();
            J.put(args, "value", Integer.valueOf(90));
            return new Decision(Route.LIGHT, "light.brightness", "", "已调亮灯光", args, false);
        }
        if (t.contains("调暗") || t.contains("暗一点")) {
            JSONObject args = new JSONObject();
            J.put(args, "value", Integer.valueOf(25));
            return new Decision(Route.LIGHT, "light.brightness", "", "已调暗灯光", args, false);
        }
        Matcher mb = P_LIGHT_BRIGHTNESS.matcher(t);
        if (mb.find()) {
            int val = parseCnOrInt(mb.group(1), -1);
            if (val >= 0 && val <= 100) {
                JSONObject args = new JSONObject();
                J.put(args, "value", Integer.valueOf(val));
                return new Decision(Route.LIGHT, "light.brightness", "", "已将灯光亮度调到" + val + "%", args, false);
            }
        }
        if (t.contains("快一点") || t.contains("加速")) {
            JSONObject args = new JSONObject();
            J.put(args, "value", Integer.valueOf(85));
            return new Decision(Route.LIGHT, "light.speed", "", "已调快灯效速度", args, false);
        }
        if (t.contains("慢一点") || t.contains("减速")) {
            JSONObject args = new JSONObject();
            J.put(args, "value", Integer.valueOf(20));
            return new Decision(Route.LIGHT, "light.speed", "", "已调慢灯效速度", args, false);
        }
        String eff = null;
        String effName = "";
        if (t.contains("彩虹") || t.contains("七彩")) { eff = "rainbow"; effName = "彩虹流光"; }
        else if (t.contains("呼吸")) { eff = "breath"; effName = "呼吸灯"; }
        else if (t.contains("跑马") || t.contains("流光")) { eff = "marquee"; effName = "流光效果"; }
        else if (t.contains("极光")) { eff = "aurora"; effName = "极光效果"; }
        else if (t.contains("律动")) { eff = "spectrum"; effName = "音乐律动"; }

        boolean wantDemo = t.contains("展示") || t.contains("演示") || t.contains("给我看")
                || t.contains("看看") || t.contains("亮一下") || t.contains("闪一下")
                || t.contains("灯光秀") || t.contains("操控灯光");
        if (eff != null) {
            JSONObject args = new JSONObject();
            J.put(args, "effect", eff);
            if (wantDemo) {
                J.put(args, "durationMs", Integer.valueOf(10000));
                return new Decision(Route.LIGHT, "light.demo", "", "好的，这就为你展示" + effName, args, false);
            }
            return new Decision(Route.LIGHT, "light.effect", "", "好的，已切换为" + effName, args, false);
        }

        for (Map.Entry<String, String> e : COLOR_HEX.entrySet()) {
            if (t.contains(e.getKey())) {
                JSONObject args = new JSONObject();
                J.put(args, "effect", "solid");
                J.put(args, "color", e.getValue());
                if (wantDemo) {
                    J.put(args, "durationMs", Integer.valueOf(10000));
                    return new Decision(Route.LIGHT, "light.demo", "", "好的，这就为你展示" + e.getKey() + "色灯光", args, false);
                }
                return new Decision(Route.LIGHT, "light.effect", "", "好的，氛围灯已切换为" + e.getKey() + "色", args, false);
            }
        }

        if (wantDemo) {
            JSONObject args = new JSONObject();
            J.put(args, "effect", "rainbow");
            J.put(args, "durationMs", Integer.valueOf(10000));
            return new Decision(Route.LIGHT, "light.demo", "", "好的，这就为你展示一段彩虹灯光", args, false);
        }

        if (t.contains("开灯") || t.contains("打开") || t.contains("开启")) {
            JSONObject args = new JSONObject();
            J.put(args, "on", Boolean.TRUE);
            return new Decision(Route.LIGHT, "light.power", "", "好的，已开启氛围灯", args, false);
        }
        return null;
    }

    private static Decision matchNightLight(String t) {
        JSONObject args = new JSONObject();
        String nlVerb = t.replace("开关", "");
        if (nlVerb.contains("关") || nlVerb.contains("停") || nlVerb.contains("取消") || nlVerb.contains("退出") || nlVerb.contains("熄灭")) {
            J.put(args, "enabled", Boolean.FALSE);
            return new Decision(Route.LIGHT, "light.night.set", "", "好的，已关闭纯夜灯模式", args, false);
        }
        J.put(args, "enabled", Boolean.TRUE);
        if (t.contains("底部") || t.contains("下面") || t.contains("底座") || t.contains("底灯")) {
            J.put(args, "part", "bottom");
        } else if (t.contains("顶部") || t.contains("上面") || t.contains("顶灯")) {
            J.put(args, "part", "top");
        } else if (t.contains("全部") || t.contains("上下")) {
            J.put(args, "part", "both");
        }
        if (t.contains("调亮") || t.contains("亮一点")) {
            J.put(args, "brightness", Integer.valueOf(65));
        } else if (t.contains("调暗") || t.contains("暗一点")) {
            J.put(args, "brightness", Integer.valueOf(18));
        } else {
            Matcher mb = P_LIGHT_BRIGHTNESS.matcher(t);
            if (mb.find()) {
                int val = parseCnOrInt(mb.group(1), -1);
                if (val >= 0 && val <= 100) J.put(args, "brightness", Integer.valueOf(val));
            }
        }
        if (t.contains("暖白")) J.put(args, "color", "#FFF0D4");
        else if (t.contains("暖黄")) J.put(args, "color", "#FFB84D");
        else if (t.contains("暖橙")) J.put(args, "color", "#FF8C1A");
        else {
            for (Map.Entry<String, String> e : COLOR_HEX.entrySet()) {
                if (t.contains(e.getKey())) {
                    J.put(args, "color", e.getValue());
                    break;
                }
            }
        }
        return new Decision(Route.LIGHT, "light.night.set", "", "好的，已开启纯夜灯模式", args, false);
    }

    private static Decision matchWeather(String t) {
        int dayOffset = 0;
        if (t.contains("后天")) dayOffset = 2;
        else if (t.contains("明天") || t.contains("明日")) dayOffset = 1;

        String city = t
                .replaceAll("^(?:请问|帮我|给我|查一下|查询|查看|看看|我想知道|想问|今天|今日|明天|明日|后天|现在|最近|这几天)+", "")
                .replaceAll("(?:今天|今日|明天|明日|后天|现在|最近|这几天|会不会|会|的)?(?:天气|气温|温度|预报|下雨|下雪|带伞|几度).*$", "")
                .replaceAll("(?:今天|今日|明天|明日|后天|现在|最近|这几天|会不会|怎么样|如何|好不好|会吗|吗|呢|啊|呀|吧|市|省|县|区)+$", "")
                .trim();
        if (city.length() > 8) city = "";
        JSONObject args = new JSONObject();
        J.put(args, "city", city);
        J.put(args, "dayOffset", Integer.valueOf(dayOffset));
        return new Decision(Route.WEATHER, "weather", city, "", args, false);
    }

    private static Decision matchMusic(String t) {
        if (P_NON_MUSIC.matcher(t).find()) return null;
        Matcher mOr = P_ONLINE_RANDOM.matcher(t);
        if (mOr.find()) {
            String rawN = mOr.group(1) != null ? mOr.group(1) : mOr.group(2);
            int cnt = (rawN == null || rawN.isEmpty()) ? 12 : Math.max(1, Math.min(20, parseCnOrInt(rawN, 12)));
            JSONObject a = new JSONObject();
            J.put(a, "count", Integer.valueOf(cnt));
            J.put(a, "onlineOnly", Boolean.TRUE);
            return hubOp("music.random", a, "");
        }
        Matcher mpa = P_PLAY_ARTIST.matcher(t);
        if (mpa.find()) {
            String cntRaw = mpa.group(1) != null ? mpa.group(1) : mpa.group(3);
            String artist = mpa.group(2) != null ? mpa.group(2) : mpa.group(4);
            artist = artist == null ? "" : artist.trim();
            if (!artist.isEmpty() && !isGenericArtistPlaceholder(artist)) {
                int cnt = 12;
                if ("几".equals(cntRaw)) cnt = 6;
                else if (cntRaw != null && !cntRaw.isEmpty()) cnt = Math.max(1, Math.min(20, parseCnOrInt(cntRaw, 12)));
                JSONObject a = new JSONObject();
                J.put(a, "artist", artist);
                J.put(a, "count", Integer.valueOf(cnt));
                return hubOp("music.play.artist", a, "");
            }
        }
        if (P_MUSIC_RANDOM.matcher(t).find()) {
            return new Decision(Route.MUSIC, "", "", "", null, false);
        }
        Matcher m = P_MUSIC_QUERY_EXPLICIT.matcher(t);
        if (m.find()) {
            String q = cleanMusicQuery(m.group(1));
            if (isGenericMusicWord(q)) q = "";
            return new Decision(Route.MUSIC, "", q, "", null, false);
        }
        Matcher ms = P_MUSIC_QUERY_WITH_SUFFIX.matcher(t);
        if (ms.find()) {
            String q = cleanMusicQuery(ms.group(1));
            if (isGenericMusicWord(q)) q = "";
            return new Decision(Route.MUSIC, "", q, "", null, false);
        }
        Matcher ml = P_MUSIC_LISTEN_SHORT.matcher(t);
        if (ml.find()) {
            String rawTail = ml.group(1).trim();
            if (!P_LISTEN_NOT_MUSIC.matcher(rawTail).find()) {
                String q = cleanMusicQuery(rawTail);
                if (!q.isEmpty() && !isGenericMusicWord(q)) {
                    return new Decision(Route.MUSIC, "", q, "", null, false);
                }
            }
        }
        Matcher mn = P_MUSIC_NOUN.matcher(t);
        if (mn.find()) {
            String q = cleanMusicQuery(mn.group(1));
            if (!q.isEmpty() && !isGenericMusicWord(q)) {
                return new Decision(Route.MUSIC, "", q, "", null, false);
            }
        }
        return null;
    }

    private static String cleanMusicQuery(String raw) {
        if (raw == null) return "";
        String q = raw.trim()
                .replaceAll("^(?:个|首|一首|点|一下|个歌|歌)+", "")
                .replaceAll("(?:吧|啊|呀|嘛|哦|呗|听听|一下)+$", "")
                .trim();
        return q;
    }

    private static boolean isGenericMusicWord(String q) {
        return q.isEmpty() || "音乐".equals(q) || "歌曲".equals(q) || "歌".equals(q)
                || "歌声".equals(q) || "个歌".equals(q) || "首歌".equals(q)
                || "点歌".equals(q) || "音乐吧".equals(q);
    }

    private static boolean isGenericArtistPlaceholder(String artist) {
        return isGenericMusicWord(artist) || "新歌".equals(artist) || "老歌".equals(artist)
                || "热门".equals(artist) || "随机".equals(artist) || "好听的歌".equals(artist)
                || artist.contains("收藏") || artist.contains("喜欢") || artist.contains("播客")
                || artist.contains("节目") || artist.contains("电台") || artist.contains("广播")
                || artist.contains("新闻") || artist.contains("故事");
    }

    private static String cleanLabel(String s) {
        if (s == null) return "";
        return s.replaceAll("^[的去来要]+", "").trim();
    }

    private static String normalize(String raw) {
        if (raw == null) return "";
        return raw.trim().replaceAll("[\\s，。！？；,.!?~]+", "");
    }

    private static Decision matchSeek(String t) {
        Matcher mr = P_SEEK_REL.matcher(t);
        if (mr.find()) {
            boolean forward = "快进".equals(mr.group(1));
            int num = parseCnOrInt(mr.group(2), -1);
            String unit = mr.group(3);
            if (num > 0) {
                long deltaMs;
                if (unit.startsWith("秒")) {
                    if ("半".equals(mr.group(2))) return null;
                    deltaMs = num * 1000L;
                } else {
                    deltaMs = "半".equals(mr.group(2)) ? 30000L : num * 60000L;
                }
                if (!forward) deltaMs = -deltaMs;
                JSONObject a = new JSONObject();
                J.put(a, "delta_ms", Long.valueOf(deltaMs));
                return hubOp("player.seek", a, forward ? "已快进" : "已快退");
            }
        }
        Matcher ma = P_SEEK_ABS.matcher(t);
        if (ma.find()) {
            int val = parseCnOrInt(ma.group(1), -1);
            String unit = ma.group(2);
            int sec = (ma.group(3) != null) ? parseCnOrInt(ma.group(3), 0) : 0;
            if (val >= 0) {
                long baseMs;
                if ("半".equals(ma.group(1))) {
                    baseMs = "小时".equals(unit) ? 1800000L : 30000L;
                } else {
                    baseMs = "小时".equals(unit) ? val * 3600000L : val * 60000L;
                }
                long ms = baseMs + Math.max(0, sec) * 1000L;
                JSONObject a = new JSONObject();
                J.put(a, "position_ms", Long.valueOf(ms));
                return hubOp("player.seek", a, "好的，已跳转播放位置");
            }
        }
        return null;
    }

    private static Decision matchSourceSwitch(String t) {
        Matcher m = P_SOURCE_SWITCH.matcher(t);
        if (!m.find()) return null;
        String raw = m.group(1) != null ? m.group(1) : m.group(2);
        if (raw == null) return null;
        String low = raw.toLowerCase();
        String src;
        if (low.contains("qq")) src = "qq";
        else if (low.contains("网易")) src = "netease";
        else if (low.contains("酷我")) src = "kuwo";
        else if (low.contains("本地") || low.contains("nas")) src = "navidrome";
        else return null;
        JSONObject a = new JSONObject();
        J.put(a, "source", src);
        return hubOp("music.source.switch", a, "");
    }

    private static Decision matchSpecialMusic(String t) {
        if (t.contains("每日推荐")) {
            JSONObject a = new JSONObject();
            J.put(a, "kind", "daily");
            return hubOp("music.special.play", a, "正在播放每日推荐");
        }
        if (t.contains("私人fm") || t.contains("私人FM") || t.contains("个性电台")) {
            JSONObject a = new JSONObject();
            J.put(a, "kind", "fm");
            return hubOp("music.special.play", a, "正在播放私人FM");
        }
        String[] radars = {"私人雷达", "新歌雷达", "时光雷达", "宝藏雷达", "乐迷雷达", "华语私人定制", "神秘雷达"};
        for (int i = 0; i < radars.length; i++) {
            if (t.contains(radars[i])) {
                JSONObject a = new JSONObject();
                J.put(a, "kind", "radar");
                J.put(a, "q", radars[i]);
                return hubOp("music.special.play", a, "正在播放" + radars[i]);
            }
        }
        if (t.contains("播客")) {
            String kw = t.replaceAll("^(?:我想听|请播|播放|放|听|打开|搜)?(?:网易)?播客", "").trim();
            JSONObject a = new JSONObject();
            J.put(a, "kind", "podcast");
            J.put(a, "q", kw);
            return hubOp("music.special.play", a, "正在为你查找网易播客");
        }
        String cleanRadio = t.replaceAll("^(?:我想听|请播|播放|放|听|来个|打开)", "").trim();
        if (cleanRadio.endsWith("电台") && cleanRadio.length() >= 3 && cleanRadio.length() <= 10) {
            JSONObject a = new JSONObject();
            J.put(a, "kind", "radio");
            J.put(a, "q", cleanRadio);
            return hubOp("music.special.play", a, "正在播放" + cleanRadio);
        }
        return null;
    }

    static int parseCnOrInt(String s, int defVal) {
        if (s == null) return defVal;
        String t = s.trim();
        if (t.isEmpty()) return defVal;
        if (t.startsWith("零") && t.length() > 1) t = t.substring(1);
        if (t.matches("\\d+")) {
            try { return Integer.parseInt(t); } catch (Throwable ignore) { return defVal; }
        }
        if ("半".equals(t)) return 30;
        if ("一百".equals(t)) return 100;
        int tenIdx = t.indexOf('十');
        if (tenIdx >= 0) {
            int tens = tenIdx == 0 ? 1 : cnDigit(t.charAt(tenIdx - 1));
            int ones = (tenIdx + 1 < t.length()) ? cnDigit(t.charAt(tenIdx + 1)) : 0;
            if (tens < 0 || ones < 0) return defVal;
            return tens * 10 + ones;
        }
        if (t.length() == 1) {
            int d = cnDigit(t.charAt(0));
            return d >= 0 ? d : defVal;
        }
        return defVal;
    }

    private static int cnDigit(char c) {
        switch (c) {
            case '零': return 0;
            case '一': return 1;
            case '二':
            case '两': return 2;
            case '三': return 3;
            case '四': return 4;
            case '五': return 5;
            case '六': return 6;
            case '七': return 7;
            case '八': return 8;
            case '九': return 9;
            default: return -1;
        }
    }
}
