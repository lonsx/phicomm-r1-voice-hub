"""Docker 语音网关（config_store + speech_engines + app 逻辑）离线自动化测试。"""
import asyncio
import importlib
import json
import os
import sys
import tempfile
import types
import unittest
from pathlib import Path
from unittest import mock

GW_DIR = Path(__file__).resolve().parent
if str(GW_DIR) not in sys.path:
    sys.path.insert(0, str(GW_DIR))


def _ensure_stubs_if_needed():
    """在未安装 FastAPI/httpx/websockets 等依赖的桌面精简环境中注入轻量 stub，以便单测运行。"""
    for mod in ("aiohttp", "edge_tts", "httpx", "websockets"):
        if mod in sys.modules:
            continue
        try:
            __import__(mod)
        except ImportError:
            m = types.ModuleType(mod)
            if mod == "aiohttp":
                m.ClientResponseError = type("ClientResponseError", (Exception,), {})
                m.ClientError = type("ClientError", (Exception,), {})
            elif mod == "httpx":
                m.ConnectError = type("ConnectError", (Exception,), {})
                m.ConnectTimeout = type("ConnectTimeout", (Exception,), {})
                m.AsyncClient = object
                m.Timeout = lambda *a, **kw: None
            elif mod == "websockets":
                async def _dummy_ws(*a, **kw):
                    raise RuntimeError("stub ws")
                m.connect = _dummy_ws
                m.exceptions = types.SimpleNamespace(
                    ConnectionClosed=type("ConnectionClosed", (Exception,), {})
                )
            elif mod == "edge_tts":
                class _DummyComm:
                    def __init__(self, *a, **kw):
                        pass
                m.Communicate = _DummyComm
            sys.modules[mod] = m


_ensure_stubs_if_needed()
import config_store  # noqa: E402
import doubao_free  # noqa: E402
import nlu_engine  # noqa: E402
import speech_engines  # noqa: E402


class GatewayCoreTest(unittest.TestCase):

    def test_config_store_persistence_and_chains(self):
        with tempfile.TemporaryDirectory() as td:
            cfg_file = Path(td) / "gateway_config.json"
            with mock.patch.dict(os.environ, {"GW_CONFIG_FILE": str(cfg_file)}, clear=False):
                config_store._CACHE.clear()
                c0 = config_store.load_config(force_reload=True)
                self.assertEqual("race", c0["asr_mode"])
                self.assertEqual(["doubao", "sf", "xf"], c0["asr_chain"])
                self.assertEqual(["doubao", "edge", "xf"], c0["tts_chain"])
                self.assertFalse(c0["allow_header_override"])

                saved = config_store.save_config({
                    "asr_mode": "priority",
                    "asr_chain": "sf_direct,doubao,xfyun",
                    "tts_chain": "xfyun,doubao,edge_tts",
                    "doubao_app_id": "app1,app2",
                    "doubao_token": "tok1\ntok2",
                    "xf_app_id": "xid1,xid2",
                    "xf_api_key": "xk1,xk2",
                    "xf_api_secret": "xs1,xs2",
                    "ai_base_url": "https://api.deepseek.com/v1",
                    "ai_api_key": "sk-gw-1,sk-gw-2",
                    "ai_model": "deepseek-chat",
                })
                self.assertEqual("priority", saved["asr_mode"])
                self.assertEqual(["sf", "doubao", "xf"], saved["asr_chain"])
                self.assertEqual(["xf", "doubao", "edge"], saved["tts_chain"])
                self.assertEqual([("app1", "tok1"), ("app2", "tok2")], config_store.pair_doubao_creds(saved))
                self.assertEqual([("xid1", "xk1", "xs1"), ("xid2", "xk2", "xs2")], config_store.pair_xf_creds(saved))

                reloaded = config_store.load_config(force_reload=True)
                self.assertEqual("deepseek-chat", reloaded["ai_model"])
                self.assertTrue(cfg_file.exists())

    def test_doubao_binary_frame_roundtrip_and_tts_resource_infer(self):
        payload = b'{"result":{"text":"\xe6\xb5\x8b\xe8\xaf\x95"}}'
        pkt = speech_engines._doubao_encode_frame(
            speech_engines._MSG_FULL_SERVER_RESP,
            speech_engines._FLAG_LAST_NO_SEQ,
            speech_engines._SER_JSON,
            speech_engines._COMP_GZIP,
            payload,
        )
        mtype, is_last, code, decoded = speech_engines._doubao_parse_frame(pkt)
        self.assertEqual(speech_engines._MSG_FULL_SERVER_RESP, mtype)
        self.assertTrue(is_last)
        self.assertEqual(0, code)
        self.assertEqual("测试", speech_engines._doubao_extract_text(decoded))
        self.assertEqual("seed-tts-1.0", speech_engines.infer_doubao_tts_resource("zh_female_cancan_mars_bigtts", "seed-tts-2.0"))
        self.assertEqual("seed-tts-2.0", speech_engines.infer_doubao_tts_resource("zh_female_vv_uranus_bigtts", "seed-tts-1.0"))

    def test_asr_race_and_priority_failover(self):
        async def _slow_db(_wav, _cfg):
            await asyncio.sleep(0.08)
            return "慢豆包结果"

        async def _fast_sf(_wav, _cfg):
            await asyncio.sleep(0.01)
            return "快速硅基识别"

        async def _fail_xf(_wav, _cfg):
            raise RuntimeError("xf error")

        cfg = dict(config_store.DEFAULT_CONFIG)
        cfg.update({
            "asr_mode": "race",
            "asr_chain": ["doubao", "sf", "xf"],
            "doubao_token": "tok1",
            "sf_api_key": "sk-1",
            "xf_app_id": "id", "xf_api_key": "k", "xf_api_secret": "s",
        })
        with mock.patch.object(speech_engines, "asr_doubao", side_effect=_slow_db), \
             mock.patch.object(speech_engines, "asr_siliconflow", side_effect=_fast_sf), \
             mock.patch.object(speech_engines, "asr_xfyun", side_effect=_fail_xf):
            txt, eng, status = asyncio.run(speech_engines.run_asr_pipeline(b"1234", cfg))
            self.assertEqual("ok", status)
            self.assertEqual("sf", eng)
            self.assertEqual("快速硅基识别", txt)

        cfg["asr_mode"] = "priority"
        cfg["asr_chain"] = ["xf", "doubao", "sf"]
        with mock.patch.object(speech_engines, "asr_doubao", side_effect=_slow_db), \
             mock.patch.object(speech_engines, "asr_siliconflow", side_effect=_fast_sf), \
             mock.patch.object(speech_engines, "asr_xfyun", side_effect=_fail_xf):
            txt, eng, status = asyncio.run(speech_engines.run_asr_pipeline(b"1234", cfg))
            self.assertEqual("ok", status)
            self.assertEqual("doubao", eng)
            self.assertEqual("慢豆包结果", txt)

    def test_tts_priority_chain_failover(self):
        speech_engines._TTS_SENT_CACHE.clear()
        cfg = dict(config_store.DEFAULT_CONFIG)
        cfg.update({
            "tts_chain": ["doubao", "edge", "xf"],
            "doubao_token": "tok1",
            "xf_app_id": "id", "xf_api_key": "k", "xf_api_secret": "s",
        })
        fake_mp3 = b"ID3" + b"\x00" * 100
        with mock.patch.object(speech_engines, "tts_doubao", side_effect=RuntimeError("db down")), \
             mock.patch.object(speech_engines, "tts_edge", return_value=fake_mp3), \
             mock.patch.object(speech_engines, "tts_xfyun", return_value=fake_mp3):
            audio, eng = asyncio.run(speech_engines.run_tts_pipeline("你好网关", cfg))
            self.assertEqual("edge", eng)
            self.assertEqual(fake_mp3, audio)

    def test_nlu_ha_weather_boundary_and_legacy_ha_ignored(self):
        cfg = config_store._coerce_config({"ha_enabled": True, "ha_url": "http://1.2.3.4:8123", "ha_token": "tok"})
        self.assertNotIn("ha_url", cfg)
        self.assertNotIn("ha_token", cfg)

        ha_hit = nlu_engine.decide("打开客厅空调", has_ha=True, has_weather=True)
        self.assertEqual("HOME_ASSISTANT", ha_hit["route"])

        ha_disabled = nlu_engine.decide("打开客厅空调", has_ha=False, has_weather=True)
        self.assertIsNone(ha_disabled)

        wt_hit = nlu_engine.decide("明天徐州天气怎么样", has_ha=True, has_weather=True)
        self.assertEqual("WEATHER", wt_hit["route"])

    def test_doubao_free_protobuf_and_streaming_merger(self):
        # Verify AsrRequest encode produces valid protobuf wire bytes
        req = doubao_free.encode_asr_request(
            token="tok_abc",
            method_name="TaskRequest",
            payload='{"timestamp_ms":123}',
            audio_data=b"\x01\x02\x03",
            request_id="req-1",
            frame_state=doubao_free.FRAME_STATE_FIRST,
        )
        self.assertIn(b"tok_abc", req)
        self.assertIn(b"TaskRequest", req)
        self.assertIn(b"\x01\x02\x03", req)

        # Build synthetic AsrResponse wire payload and decode
        resp_pb = (
            doubao_free._pb_encode_str(1, "req-1")
            + doubao_free._pb_encode_str(4, "SessionFinished")
            + doubao_free._pb_encode_int(5, 20000000)
            + doubao_free._pb_encode_str(6, "OK")
            + doubao_free._pb_encode_str(7, '{"results":[{"index":0,"text":"播放十年"}]}')
        )
        dec = doubao_free.decode_asr_response(resp_pb)
        self.assertEqual("req-1", dec["request_id"])
        self.assertEqual("SessionFinished", dec["message_type"])
        self.assertEqual(20000000, dec["status_code"])
        self.assertEqual("OK", dec["status_message"])
        self.assertIn("播放十年", dec["result_json"])

        # StreamingMerger handles interim -> two-pass -> empty final -> final cleanly
        m = doubao_free.StreamingMerger()
        m.accept_json({"results": [{"index": 0, "text": "播放", "is_interim": True}], "extra": {"audio_duration": 400}})
        m.accept_json({"results": [{"index": 0, "text": "播放十年", "is_interim": False}], "extra": {"audio_duration": 800}})
        m.accept_json({"results": [{"index": 1, "text": "", "is_interim": False, "is_vad_finished": True}], "extra": {"audio_duration": 1000}})
        self.assertEqual("播放十年", m.text())

    def test_doubao_ime_creds_cache_and_retry(self):
        with tempfile.TemporaryDirectory() as td:
            cred_file = Path(td) / "ime_creds.json"
            with mock.patch.dict(os.environ, {"GW_DOUBAO_IME_FILE": str(cred_file)}, clear=False):
                doubao_free._IME_ASYNC_LOCK = None
                with mock.patch.object(doubao_free, "register_ime_device", return_value={"device_id": "123456", "cdid": "c1", "token": ""}) as m_reg, \
                     mock.patch.object(doubao_free, "fetch_ime_token", side_effect=["tok1", "tok2"]) as m_tok:
                    c1 = asyncio.run(doubao_free.ensure_ime_creds())
                    self.assertEqual("123456", c1["device_id"])
                    self.assertEqual("tok1", c1["token"])
                    self.assertEqual(1, m_reg.call_count)
                    # Second call hits disk cache
                    c2 = asyncio.run(doubao_free.ensure_ime_creds())
                    self.assertEqual("tok1", c2["token"])
                    self.assertEqual(1, m_reg.call_count)
                    # Force token refresh does not re-register device
                    with mock.patch.object(doubao_free, "_doubao_ime_once", side_effect=[RuntimeError("TaskFailed token expired"), "明天天气"]) as m_once:
                        txt = asyncio.run(doubao_free.asr_doubao_ime(b"\x00" * 1000, dict(config_store.DEFAULT_CONFIG)))
                        self.assertEqual("明天天气", txt)
                        self.assertEqual(2, m_tok.call_count)
                        self.assertEqual(2, m_once.call_count)

    def test_doubao_web_session_url_and_auth_error(self):
        with tempfile.TemporaryDirectory() as td:
            sess_file = Path(td) / "web_sess.json"
            with mock.patch.dict(os.environ, {"GW_DOUBAO_WEB_FILE": str(sess_file)}, clear=False):
                self.assertFalse(doubao_free.web_session_status()["logged"])
                cookies = doubao_free.parse_cookie_header("sessionid=abc; ttwid=xyz")
                self.assertEqual({"sessionid": "abc", "ttwid": "xyz"}, cookies)
                doubao_free.save_web_session({"cookies": cookies, "device_id": "111", "web_id": "222", "nickname": "测试用户"})
                st = doubao_free.web_session_status()
                self.assertTrue(st["logged"])
                self.assertEqual("测试用户", st["nickname"])
                url = doubao_free.build_doubao_web_ws_url("111", "222")
                self.assertIn("ws-samantha.doubao.com/samantha/audio/asr", url)
                self.assertIn("device_id=111", url)
                self.assertIn("web_id=222", url)
                self.assertIn("format=pcm", url)
                self.assertEqual(("播放周杰伦", False), doubao_free._handle_web_message('{"code":0,"event":"result","result":{"Text":"播放周杰伦"}}'))
                self.assertEqual(("", True), doubao_free._handle_web_message('{"code":0,"event":"finish"}'))
                with self.assertRaises(doubao_free.DoubaoWebAuthError):
                    doubao_free._handle_web_message('{"code":709599054,"message":"expired"}')
                doubao_free.clear_web_session()
                self.assertFalse(doubao_free.web_session_status()["logged"])

    def test_asr_pipeline_supports_doubao_ime_and_web_aliases(self):
        cfg = config_store._coerce_config({"asr_chain": "doubao_free,doubao_say,sf", "asr_mode": "priority"})
        self.assertEqual(["doubao_ime", "doubao_web", "sf"], cfg["asr_chain"])
        with mock.patch.object(speech_engines, "asr_doubao_ime", return_value="打开客厅灯"), \
             mock.patch.object(speech_engines, "load_web_session", return_value={"cookies": {"a": "b"}, "device_id": "1", "web_id": "2"}):
            txt, eng, status = asyncio.run(speech_engines.run_asr_pipeline(b"1234", cfg))
            self.assertEqual("ok", status)
            self.assertEqual("doubao_ime", eng)
            self.assertEqual("打开客厅灯", txt)

    def test_doubao_web_tts_url_stream_and_failover(self):
        self.assertEqual("zh_male_yangguang_conversation_v4_wvae_bigtts", doubao_free.resolve_web_tts_speaker("yangguang"))
        url = doubao_free.build_doubao_web_tts_url(
            "111", "222", speaker="taozi", audio_format="mp3", speech_rate=0.25, pitch=-0.1
        )
        self.assertIn("ws-samantha.doubao.com/samantha/audio/tts", url)
        self.assertIn("speaker=zh_female_taozi_conversation_v4_wvae_bigtts", url)
        self.assertIn("format=mp3", url)
        self.assertIn("speech_rate=25", url)
        self.assertIn("pitch=-10", url)

        fake_mp3 = b"ID3" + b"\x11" * 120

        class _FakeWs:
            def __init__(self):
                self.sent = []
                self._msgs = [
                    json.dumps({"event": "open_success"}),
                    fake_mp3[:60],
                    fake_mp3[60:],
                    json.dumps({"event": "sentence_end"}),
                    json.dumps({"event": "finish"}),
                ]
            async def __aenter__(self): return self
            async def __aexit__(self, *a): return False
            async def send(self, m): self.sent.append(json.loads(m))
            async def recv(self):
                if not self._msgs:
                    raise doubao_free.websockets.exceptions.ConnectionClosed()
                return self._msgs.pop(0)

        fws = _FakeWs()
        with tempfile.TemporaryDirectory() as td:
            sess_file = Path(td) / "web_sess.json"
            with mock.patch.dict(os.environ, {"GW_DOUBAO_WEB_FILE": str(sess_file)}, clear=False):
                doubao_free.save_web_session({"cookies": {"sessionid": "s1"}, "device_id": "111", "web_id": "222"})
                with mock.patch.object(doubao_free, "_ws_connect", return_value=fws):
                    audio = asyncio.run(doubao_free.tts_doubao_web("你好豆包", dict(config_store.DEFAULT_CONFIG)))
                    self.assertEqual(fake_mp3, audio)
                    self.assertEqual({"event": "text", "text": "你好豆包"}, fws.sent[0])
                    self.assertEqual({"event": "finish"}, fws.sent[1])

                # TTS pipeline picks doubao_web when logged in and placed first
                speech_engines._TTS_SENT_CACHE.clear()
                cfg = config_store._coerce_config({"tts_chain": "doubao_web,edge", "doubao_web_tts_speed": 2.0})
                self.assertEqual(1.0, cfg["doubao_web_tts_speed"])
                with mock.patch.object(speech_engines, "tts_doubao_web", return_value=fake_mp3):
                    out, used = asyncio.run(speech_engines.run_tts_pipeline("测试合成", cfg))
                    self.assertEqual("doubao_web", used)
                    self.assertEqual(fake_mp3, out)

                # Failover to edge if doubao_web throws auth error
                speech_engines._TTS_SENT_CACHE.clear()
                with mock.patch.object(speech_engines, "tts_doubao_web", side_effect=doubao_free.DoubaoWebAuthError("expired")), \
                     mock.patch.object(speech_engines, "tts_edge", return_value=fake_mp3):
                    out2, used2 = asyncio.run(speech_engines.run_tts_pipeline("测试回退", cfg))
                    self.assertEqual("edge", used2)
                    self.assertEqual(fake_mp3, out2)

    def test_doubao_web_qr_warmup_and_2156_retryable(self):
        class _FakeCookie:
            def __init__(self, name, value):
                self.name = name
                self.value = value

        class _FakeJar:
            def __init__(self):
                self.jar = []

        class _FakeResp:
            def __init__(self, data):
                self._data = data
                self.headers = {"x-tt-logid": "log-test-1"}
            def raise_for_status(self):
                pass
            def json(self):
                return self._data

        calls = []

        class _FakeClient:
            def __init__(self, *a, **kw):
                self.cookies = _FakeJar()
                self.init_cookies = kw.get("cookies") or {}
            async def __aenter__(self):
                return self
            async def __aexit__(self, *a):
                return False
            async def get(self, url, params=None, headers=None):
                calls.append((url, dict(headers or {}), dict(self.init_cookies)))
                if url == doubao_free.WEB_LOGIN_URL:
                    self.cookies.jar.append(_FakeCookie("ttwid", "tw1"))
                    return _FakeResp({})
                if url == doubao_free.WEB_QR_GET_URL:
                    self.cookies.jar.extend([
                        _FakeCookie("odin_tt", "od1"),
                        _FakeCookie("passport_csrf_token", "cs1"),
                    ])
                    return _FakeResp({"message": "success", "data": {"token": "tok_2156", "qrcode": "abc"}})
                return _FakeResp({
                    "message": "error",
                    "data": {"error_code": 2156, "description": "服务繁忙，请刷新页面或清除缓存后重试", "status": ""},
                })

        doubao_free._QR_SESSIONS.clear()
        with mock.patch.object(doubao_free.httpx, "AsyncClient", _FakeClient):
            started = asyncio.run(doubao_free.doubao_web_qr_start())
            self.assertTrue(started["ok"])
            self.assertEqual("tok_2156", started["token"])
            self.assertEqual(doubao_free.WEB_LOGIN_URL, calls[0][0])
            self.assertEqual(doubao_free.WEB_QR_GET_URL, calls[1][0])
            saved_ck = doubao_free._QR_SESSIONS["tok_2156"]["cookies"]
            self.assertEqual("tw1", saved_ck["ttwid"])
            self.assertEqual("od1", saved_ck["odin_tt"])
            self.assertEqual("cs1", saved_ck["passport_csrf_token"])

            checked = asyncio.run(doubao_free.doubao_web_qr_check("tok_2156"))
            self.assertTrue(checked["ok"])
            self.assertEqual("busy", checked["status"])
            self.assertTrue(checked["retryable"])
            self.assertEqual(2156, checked["error_code"])
            self.assertEqual("cs1", calls[2][1].get("x-tt-passport-csrf-token"))
            self.assertEqual("tw1", calls[2][2].get("ttwid"))
        doubao_free._QR_SESSIONS.clear()


if __name__ == "__main__":
    unittest.main()
