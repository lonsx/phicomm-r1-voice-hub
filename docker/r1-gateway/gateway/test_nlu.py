"""NLU 全量规则与 [CMD:...] 回归测试（直接加载 nlu_engine，不启动网络服务）。"""
import datetime
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import nlu_engine  # noqa: E402


class NluRuleTest(unittest.TestCase):

    def test_general_questions_do_not_trigger_actions(self):
        questions = [
            "大模型是什么", "我想知道大模型是什么", "暂停播放是什么意思",
            "如何进入休眠模式", "电脑休眠是什么", "播放功能怎么用",
            "蓝牙是什么", "大模型能做什么", "马能骑吗", "花为什么这样红",
        ]
        for text in questions:
            with self.subTest(text=text):
                self.assertIsNone(nlu_engine.decide(text, has_ha=True, has_weather=True))

    def test_playback_volume_and_alarm_vol(self):
        self.assertEqual("pause", nlu_engine.decide("暂停")["action"])
        self.assertEqual("resume", nlu_engine.decide("继续播放")["action"])
        self.assertEqual("next", nlu_engine.decide("下一首")["action"])
        self.assertEqual("volume_up", nlu_engine.decide("音量调大一点")["action"])
        v = nlu_engine.decide("把音量调到六十")
        self.assertEqual("set_volume", v["action"])
        self.assertEqual(60, v["args"]["volume"])
        av = nlu_engine.decide("闹钟音量调到75")
        self.assertEqual("HUB_OP", av["route"])
        self.assertEqual("cfg.set", av["action"])
        self.assertEqual("alarm.volume", av["args"]["key"])
        self.assertEqual(75, av["args"]["value"])

    def test_music_book_fm_news_fav(self):
        m = nlu_engine.decide("播放周杰伦的晴天")
        self.assertEqual("music", m["type"])
        self.assertEqual("周杰伦的晴天", m["query"])

        art = nlu_engine.decide("来5首邓丽君")
        self.assertEqual("music.play.artist", art["action"])
        self.assertEqual("邓丽君", art["args"]["artist"])
        self.assertEqual(5, art["args"]["count"])

        rnd = nlu_engine.decide("换一批")
        self.assertEqual("music.random", rnd["action"])

        bk = nlu_engine.decide("继续听三体")
        self.assertEqual("book.play", bk["action"])
        self.assertEqual("三体", bk["args"]["q"])
        self.assertTrue(bk["args"]["resume"])

        for q in (
            "播放晚安，妈妈睡前故事。",
            "播放晚安妈妈睡前故事",
            "帮我放个童话故事",
            "听睡前故事",
            "来一集儿童故事",
            "播放单田芳评书",
            "给我放个郭德纲相声",
        ):
            with self.subTest(story=q):
                r = nlu_engine.decide(q)
                self.assertIsNotNone(r)
                self.assertEqual("BOOK", r["route"])
        # 创作类/讲故事及含“故事”的歌名不得误路由至有声书
        for q in ("讲个故事", "给我讲个睡前故事", "我想听你讲故事", "睡前故事是什么"):
            with self.subTest(non_book=q):
                self.assertIsNone(nlu_engine.decide(q))
        ms = nlu_engine.decide("播放故事里的事")
        self.assertTrue(ms is None or ms["route"] != "BOOK")

        prg = nlu_engine.decide("收藏这本有声书")
        self.assertEqual("prog.add", prg["action"])

        fm = nlu_engine.decide("打开FM101.7")
        self.assertEqual("radio.play", fm["action"])
        self.assertIn("101.7", fm["args"]["q"])

        fav = nlu_engine.decide("收藏这首歌")
        self.assertEqual("FAV_CURRENT", fav["route"])
        self.assertEqual("add", fav["action"])

    def test_light_sleep_alarm_weather_ha(self):
        now = datetime.datetime(2026, 12, 18, 10, 0, 0)
        al = nlu_engine.decide("10分钟后提醒我喝水", now=now)
        self.assertEqual("ALARM_ADD", al["route"])
        self.assertEqual(10, al["args"]["hour"])
        self.assertEqual(10, al["args"]["minute"])

        slp = nlu_engine.decide("30分钟后停止播放")
        self.assertEqual("SLEEP_TIMER", slp["route"])
        self.assertEqual(30, slp["args"]["minutes"])

        nl = nlu_engine.decide("夜灯只开下面的灯调成暖橙亮度20")
        self.assertEqual("LIGHT", nl["route"])
        self.assertEqual("light.night.set", nl["action"])
        self.assertEqual("bottom", nl["args"]["part"])
        self.assertEqual("#FF8C1A", nl["args"]["color"])
        self.assertEqual(20, nl["args"]["brightness"])

        wt = nlu_engine.decide("明天徐州天气怎么样", has_weather=True)
        self.assertEqual("WEATHER", wt["route"])
        self.assertEqual("徐州", wt["args"]["city"])
        self.assertEqual(1, wt["args"]["dayOffset"])

        ha = nlu_engine.decide("打开客厅空调", has_ha=True)
        self.assertEqual("HOME_ASSISTANT", ha["route"])
        for q in ("现在室内气温多少", "室内的温度是多少", "家里现在几度", "屋里热不热", "房间温湿度", "客厅几度"):
            with self.subTest(q=q):
                self.assertEqual("HOME_ASSISTANT", nlu_engine.decide(q, has_ha=True, has_weather=True)["route"])
        self.assertEqual("WEATHER", nlu_engine.decide("今天室外温度多少", has_ha=True, has_weather=True)["route"])
        self.assertEqual("WEATHER", nlu_engine.decide("今天气温多少", has_ha=True, has_weather=True)["route"])

    def test_llm_cmd_tag_parsing(self):
        r = nlu_engine.parse_llm_command("[CMD:music|十年]好的，这就为您播放。", "帮我放首歌")
        self.assertEqual("MUSIC", r["command"]["route"])
        self.assertEqual("十年", r["command"]["query"])
        self.assertEqual("好的，这就为您播放。", r["clean_reply"])

        meta_blocked = nlu_engine.parse_llm_command("[CMD:stop]暂停播放的意思是停止。", "暂停播放是什么意思")
        self.assertIsNone(meta_blocked["command"])

        ld = nlu_engine.parse_llm_command("[CMD:light|rainbow]好嘞，给您展示彩虹灯光。", "展示一段彩虹灯光")
        self.assertEqual("LIGHT", ld["command"]["route"])
        self.assertEqual("light.demo", ld["command"]["action"])
        self.assertEqual("rainbow", ld["command"]["args"]["effect"])
        self.assertEqual(10000, ld["command"]["args"]["durationMs"])

        ld2 = nlu_engine.decide("给我展示一下七彩灯光")
        self.assertEqual("light.demo", ld2["action"])
        self.assertEqual("rainbow", ld2["args"]["effect"])
        self.assertEqual(10000, ld2["args"]["durationMs"])

        ld3 = nlu_engine.decide("给我看灯光秀")
        self.assertEqual("light.demo", ld3["action"])
        self.assertEqual("rainbow", ld3["args"]["effect"])


if __name__ == "__main__":
    unittest.main()
