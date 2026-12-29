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
                class _DummyAsyncClient:
                    def __init__(self, *a, **kw):
                        pass
                    async def __aenter__(self):
                        return self
                    async def __aexit__(self, *a):
                        return False
                m.AsyncClient = _DummyAsyncClient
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
    if "fastapi" not in sys.modules:
        try:
            __import__("fastapi")
        except ImportError:
            fa = types.ModuleType("fastapi")
            class _DummyApp:
                def __init__(self, *a, **kw):
                    self.routes = []
                def middleware(self, *a, **kw):
                    return lambda fn: fn
                def add_middleware(self, *a, **kw):
                    pass
                def _reg(self, method, path):
                    def _dec(fn):
                        self.routes.append(types.SimpleNamespace(path=path, methods={method}))
                        return fn
                    return _dec
                def get(self, p, *a, **kw): return self._reg("GET", p)
                def post(self, p, *a, **kw): return self._reg("POST", p)
                def delete(self, p, *a, **kw): return self._reg("DELETE", p)
                def websocket(self, p, *a, **kw): return self._reg("WS", p)
            fa.FastAPI = _DummyApp
            fa.File = lambda *a, **kw: None
            fa.Request = object
            fa.UploadFile = object
            fa.WebSocket = object
            fa.WebSocketDisconnect = type("WebSocketDisconnect", (Exception,), {})
            fa_mw = types.ModuleType("fastapi.middleware")
            fa_cors = types.ModuleType("fastapi.middleware.cors")
            fa_cors.CORSMiddleware = object
            fa_resp = types.ModuleType("fastapi.responses")
            for cls_name in ("HTMLResponse", "JSONResponse", "Response", "StreamingResponse"):
                setattr(fa_resp, cls_name, type(cls_name, (), {}))
            sys.modules["fastapi"] = fa
            sys.modules["fastapi.middleware"] = fa_mw
            sys.modules["fastapi.middleware.cors"] = fa_cors
            sys.modules["fastapi.responses"] = fa_resp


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
                    # Transient 50700000 service discovery failure hedges fresh WSS WITHOUT refreshing token or re-registering
                    # 1.5.10 frontierx URL & headers + SDK key + retry policy
                    fx_url, fx_hdrs = doubao_free.build_ime_ws_endpoint("123456", endpoint="frontierx")
                    self.assertIn("frontierx-audio-ime.doubao.com/api/v1/ws", fx_url)
                    self.assertEqual("2", fx_hdrs.get("sdk-version"))
                    self.assertEqual("123456+W", fx_hdrs.get("x-tt-e-k"))
                    self.assertEqual("OrnqKvSSrs", doubao_free.IME_SDK_APP_KEY)
                    leg_url, leg_hdrs = doubao_free.build_ime_ws_endpoint("123456", endpoint="legacy")
                    self.assertIn("frontier-audio-ime-ws.doubao.com/ocean/api/v1/ws", leg_url)
                    self.assertNotIn("sdk-version", leg_hdrs)
                    self.assertNotIn("x-tt-e-k", leg_hdrs)

                    err_507 = RuntimeError("doubao_ime SessionFailed: 50700000 read backend response: rpc error: code = 2 desc = service discovery failure")
                    err_402 = RuntimeError("doubao_ime StartSession failed: 40200011 concurrency quota exceeded: key:original.sami.ASR")
                    err_400 = RuntimeError("doubao_ime StartSession failed: 40000000 no access right")
                    self.assertTrue(doubao_free._is_ime_transient_error(err_507))
                    self.assertTrue(doubao_free._is_ime_non_retryable_error(err_402))
                    self.assertTrue(doubao_free._is_ime_non_retryable_error(err_400))
                    self.assertFalse(doubao_free._is_ime_transient_error(err_402))
                    self.assertFalse(doubao_free._is_ime_auth_error(err_507))
                    self.assertFalse(doubao_free._is_ime_auth_error(err_402))
                    self.assertTrue(doubao_free._is_ime_auth_error(RuntimeError("TaskFailed token expired")))
                    # 50700000 retries without refreshing token or re-registering device
                    with mock.patch.object(doubao_free, "_doubao_ime_once", side_effect=[err_507, "你好，语音测试。"]) as m_once:
                        txt = asyncio.run(doubao_free.asr_doubao_ime(b"\x00" * 1000, dict(config_store.DEFAULT_CONFIG)))
                        self.assertEqual("你好，语音测试。", txt)
                        self.assertEqual(2, m_tok.call_count)
                        self.assertEqual(1, m_reg.call_count)
                        self.assertEqual(2, m_once.call_count)
                    # 40200011 fails immediately with zero retries
                    with mock.patch.object(doubao_free, "_doubao_ime_once", side_effect=[err_402, "unused"]) as m_once:
                        with self.assertRaises(RuntimeError):
                            asyncio.run(doubao_free.asr_doubao_ime(b"\x00" * 1000, dict(config_store.DEFAULT_CONFIG)))
                        self.assertEqual(1, m_once.call_count)

                    # frontierx silent finish (pk=3 heartbeats + SessionFinished, no text) triggers retry and recovers
                    err_silent = RuntimeError("doubao_ime silent finish (packet_number=3, heartbeats=12, send_ms=250.0, avg_iv_ms=2.0)")
                    self.assertTrue(doubao_free._is_ime_transient_error(err_silent))
                    self.assertFalse(doubao_free._is_ime_non_retryable_error(err_silent))
                    self.assertFalse(doubao_free._is_ime_auth_error(err_silent))
                    with mock.patch.object(doubao_free, "_doubao_ime_once", side_effect=[err_silent, "你好，语音测试。"]) as m_once:
                        txt = asyncio.run(doubao_free.asr_doubao_ime(b"\x00" * 1000, dict(config_store.DEFAULT_CONFIG)))
                        self.assertEqual("你好，语音测试。", txt)
                        self.assertEqual(2, m_once.call_count)

    def test_doubao_ime_silent_finish_detection_and_pacing(self):
        def _pb_resp(mt, code=20000000, msg="OK", rj=""):
            out = (
                doubao_free._pb_encode_str(1, "req-x")
                + doubao_free._pb_encode_str(4, mt)
                + doubao_free._pb_encode_int(5, code)
                + doubao_free._pb_encode_str(6, msg)
            )
            if rj:
                out += doubao_free._pb_encode_str(7, rj)
            return out

        class _SilentFinishWs:
            def __init__(self, msgs):
                self._msgs = list(msgs)
            async def __aenter__(self): return self
            async def __aexit__(self, *a): return False
            async def send(self, _data): pass
            async def recv(self):
                if not self._msgs:
                    raise asyncio.TimeoutError()
                return self._msgs.pop(0)

        silent_msgs = [
            _pb_resp("TaskStarted"),
            _pb_resp("SessionStarted"),
            _pb_resp("TaskResponse", rj='{"results":null,"extra":{"packet_number":0,"heartbeat_num":0}}'),
            _pb_resp("TaskResponse", rj='{"results":null,"extra":{"packet_number":3,"heartbeat_num":1}}'),
            _pb_resp("TaskResponse", rj='{"results":null,"extra":{"packet_number":3,"heartbeat_num":2}}'),
            _pb_resp("SessionFinished"),
        ]
        creds = {"device_id": "123456", "token": "tok"}
        frames = [b"\x01\x02", b"\x03\x04", b"\x05\x06"]
        with mock.patch.object(doubao_free, "_ws_connect", return_value=_SilentFinishWs(silent_msgs)):
            with self.assertRaises(RuntimeError) as ctx:
                asyncio.run(doubao_free._doubao_ime_once(
                    bytes(100), creds, {"asr_timeout_s": 4.0}, opus_frames=frames, frame_pace_ms=0.0
                ))
        self.assertIn("silent finish", str(ctx.exception))
        self.assertIn("packet_number=3", str(ctx.exception))
        self.assertIn("heartbeats=3", str(ctx.exception))

        # Verify default fast pacing constant matches frontierx sweet spot
        self.assertGreaterEqual(doubao_free.IME_FAST_PACE_MS, 2.0)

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

    def test_doubao_ext_zip_and_pending_cookie_flow(self):
        import io
        import zipfile
        import doubao_ext
        import app as gw_app

        # 1. Extension ZIP embeds exact gateway URL and valid manifest/config
        zbytes = doubao_ext.build_extension_zip("http://192.168.1.12:8090/")
        with zipfile.ZipFile(io.BytesIO(zbytes), "r") as zf:
            names = set(zf.namelist())
            self.assertTrue({"manifest.json", "config.json", "background.js", "popup.html", "popup.js", "README.txt"}.issubset(names))
            manifest = json.loads(zf.read("manifest.json").decode("utf-8"))
            cfg = json.loads(zf.read("config.json").decode("utf-8"))
            self.assertEqual(3, manifest["manifest_version"])
            self.assertEqual("1.0.1", manifest["version"])
            self.assertIn("http://192.168.1.12:8090/*", manifest["host_permissions"])
            self.assertIn("*://*.doubao.com/*", manifest["host_permissions"])
            self.assertIn("*://doubao.com/*", manifest["host_permissions"])
            self.assertEqual("http://192.168.1.12:8090", cfg["gateway_url"])

        # 2. LAN origin guard allows browser extensions while blocking public HTTP(S) origins
        import re
        self.assertTrue(gw_app._is_lan_origin("chrome-extension://abcdefghijklmnopabcdefghijklmnop"))
        self.assertTrue(gw_app._is_lan_origin("moz-extension://12345678-1234-1234-1234-1234567890ab"))
        self.assertFalse(gw_app._is_lan_origin("https://evil.example.com"))
        self.assertFalse(gw_app._is_lan_origin("chrome-extension://bad!"))
        self.assertIsNotNone(re.match(gw_app._LAN_ORIGIN_RE, "chrome-extension://abcdefghijklmnopabcdefghijklmnop"))
        self.assertIsNone(re.match(gw_app._LAN_ORIGIN_RE, "https://evil.example.com"))
        route_map = {(r.path, tuple(sorted(r.methods))) for r in gw_app.app.routes if "doubao_web" in r.path}
        self.assertIn(("/api/doubao_web/qr/start", ("POST",)), route_map)
        self.assertIn(("/api/doubao_web/qr/poll", ("GET",)), route_map)
        self.assertIn(("/api/doubao_web/qr", ("DELETE",)), route_map)
        self.assertIn(("/api/doubao_web/extension.zip", ("GET",)), route_map)
        self.assertIn(("/api/doubao_web/pending_cookie", ("GET",)), route_map)
        self.assertIn(("/api/doubao_web/pending_cookie", ("POST",)), route_map)
        self.assertIn(("/api/doubao_web/pending_cookie", ("DELETE",)), route_map)
        self.assertIn(("/api/doubao_web/pending_cookie/apply", ("POST",)), route_map)

        # 3. Pending cookie staging validates required cookies, masks GET output, and applies cleanly
        doubao_free.clear_pending_web_cookie()
        self.assertFalse(doubao_free.get_pending_web_cookie()["has_pending"])
        with self.assertRaises(ValueError):
            doubao_free.stage_pending_web_cookie("ttwid=only_ttwid")

        staged = doubao_free.stage_pending_web_cookie(
            "sessionid_ss=sec_ss; sid_tt=st_1; uid_tt_ss=uid_ss; ttwid=tw000",
            source="extension",
        )
        self.assertTrue(staged["has_pending"])
        self.assertEqual([], staged["missing_required"])
        self.assertEqual(4, staged["cookie_count"])
        doubao_free.clear_pending_web_cookie()

        staged = doubao_free.stage_pending_web_cookie(
            "sessionid=sec123; sid_guard=guard456; uid_tt=uid789; ttwid=tw000",
            source="extension",
        )
        self.assertTrue(staged["has_pending"])
        self.assertEqual(4, staged["cookie_count"])
        self.assertEqual([], staged["missing_required"])
        self.assertNotIn("sec123", json.dumps(staged))
        self.assertNotIn("cookies", staged)

        with tempfile.TemporaryDirectory() as td:
            with mock.patch.dict(os.environ, {"GW_DATA_DIR": td}), \
                 mock.patch.object(doubao_free, "_fetch_profile_nickname", return_value="测试用户"):
                sess = asyncio.run(doubao_free.apply_pending_web_cookie())
                self.assertTrue(sess["logged"])
                self.assertEqual("测试用户", sess["nickname"])
                self.assertEqual(4, sess["cookie_count"])
                self.assertFalse(doubao_free.get_pending_web_cookie()["has_pending"])
                loaded = doubao_free.load_web_session()
                self.assertIsNotNone(loaded)
                self.assertEqual("sec123", loaded["cookies"]["sessionid"])
        doubao_free.clear_pending_web_cookie()

    def test_doubao_web_probe_aac_and_profile_v2(self):
        # Legacy mp3 format config coerces to aac (server rejects mp3 with 710020702)
        coerced = config_store._coerce_config({"doubao_web_tts_format": "mp3"})
        self.assertEqual("aac", coerced["doubao_web_tts_format"])

        # probe_mode fast-returns on first valid server ack frame
        class _FakeProbeWs:
            async def __aenter__(self): return self
            async def __aexit__(self, *a): return False
            async def send(self, data): pass
            async def recv(self):
                return json.dumps({"code": 0, "event": "result", "result": {"Text": ""}})

        with tempfile.TemporaryDirectory() as td:
            with mock.patch.dict(os.environ, {"GW_DATA_DIR": td}):
                doubao_free.save_web_session({
                    "cookies": {"sessionid": "s", "sid_guard": "g", "uid_tt": "u"},
                    "device_id": "1",
                    "web_id": "2",
                })
                with mock.patch.object(doubao_free, "_ws_connect", return_value=_FakeProbeWs()):
                    with self.assertRaises(doubao_free.DoubaoNoSpeech):
                        asyncio.run(doubao_free.asr_doubao_web(bytes(9600), {"asr_timeout_s": 5.0}, probe_mode=True))

        # Profile nickname parses passport/account/info/v2 screen_name
        class _FakeProfResp:
            status_code = 200
            def json(self):
                return {"message": "success", "data": {"screen_name": "豆包昵称"}}

        class _FakeHttp:
            async def get(self, url, headers=None, timeout=None):
                return _FakeProfResp()

        with mock.patch.object(doubao_free, "_get_doubao_http", return_value=_FakeHttp()):
            nick = asyncio.run(doubao_free._fetch_profile_nickname({"sessionid": "s"}))
            self.assertEqual("豆包昵称", nick)

        # Verify local bundled 16kHz PCM WAV loads with NO Doubao login dependency
        self.assertIn("format=pcm", doubao_free.build_doubao_web_tts_url("111", "222", audio_format="pcm"))
        doubao_free._TEST_SPEECH_CACHE.clear()
        with mock.patch.object(doubao_free, "load_web_session", return_value=None):
            w1 = asyncio.run(doubao_free.get_test_speech_wav())
            w2 = asyncio.run(doubao_free.get_test_speech_wav())
            self.assertTrue(w1.startswith(b"RIFF"))
            self.assertGreater(len(w1), 40000)
            self.assertEqual(w1, w2)
        doubao_free._TEST_SPEECH_CACHE.clear()

    def test_streaming_switches_and_webui_labels(self):
        cfg = config_store._coerce_config({
            "doubao_asr_stream": False,
            "doubao_web_asr_stream": False,
            "xf_asr_stream": False,
            "doubao_tts_stream": False,
            "doubao_web_tts_stream": False,
            "edge_tts_stream": False,
            "xf_tts_stream": False,
        })
        for k in (
            "doubao_asr_stream", "doubao_web_asr_stream", "xf_asr_stream",
            "doubao_tts_stream", "doubao_web_tts_stream", "edge_tts_stream", "xf_tts_stream",
        ):
            self.assertFalse(cfg[k], k)
        for eng in ("doubao", "doubao_web", "edge", "xf"):
            self.assertFalse(speech_engines.is_tts_stream_enabled(eng, cfg))
            self.assertTrue(speech_engines.is_tts_stream_enabled(eng, config_store.DEFAULT_CONFIG))
        self.assertFalse(speech_engines.is_tts_stream_enabled("unknown", config_store.DEFAULT_CONFIG))

        import webui_html
        html = webui_html.GATEWAY_WEBUI_HTML
        for marker in (
            'id="doubao_asr_stream"', 'id="doubao_web_asr_stream"', 'id="xf_asr_stream"',
            'id="doubao_tts_stream"', 'id="doubao_web_tts_stream"', 'id="edge_tts_stream"', 'id="xf_tts_stream"',
            '支持流式输入', '支持流式输出', '非流式 · 整段上传',
        ):
            self.assertIn(marker, html)

    def test_asr_stream_pipeline_race_priority_and_fallback(self):
        # 1. Race mode: fast streaming engine wins & cancels slow engine
        async def _run_race():
            q = asyncio.Queue()

            async def _fast(pq, cfg):
                chunks = []
                while True:
                    c = await pq.get()
                    if c is None:
                        break
                    chunks.append(c)
                self.assertEqual(b"ab" * 400, b"".join(chunks))
                return "你好音箱"

            async def _slow(pq, cfg):
                await asyncio.sleep(5.0)
                return "慢速结果"

            async def _feed():
                await q.put(b"ab" * 200)
                await asyncio.sleep(0.01)
                await q.put(b"ab" * 200)
                await q.put(None)

            cfg = config_store._coerce_config({
                "asr_chain": "doubao_ime,xf",
                "asr_mode": "race",
                "xf_app_id": "a", "xf_api_key": "k", "xf_api_secret": "s",
            })
            with mock.patch.object(speech_engines, "asr_doubao_ime_stream", side_effect=_fast), \
                 mock.patch.object(speech_engines, "asr_xfyun_stream", side_effect=_slow):
                feed_t = asyncio.create_task(_feed())
                res = await speech_engines.run_asr_stream_pipeline(q, cfg)
                await feed_t
                return res

        txt, eng, status = asyncio.run(_run_race())
        self.assertEqual(("你好音箱", "doubao_ime", "ok"), (txt, eng, status))

        # 2. Priority mode: primary stream fails -> falls back to buffered non-streaming sf on EOF
        async def _run_priority_fallback():
            q = asyncio.Queue()

            async def _fail_stream(pq, cfg):
                await pq.get()
                raise RuntimeError("upstream reset")

            async def _sf_ok(wav, cfg):
                self.assertTrue(wav.startswith(b"RIFF"))
                self.assertEqual(1044, len(wav))  # 44B WAV header + 1000B PCM
                return "现在几点了"

            async def _feed():
                await q.put(b"\x01\x02" * 250)
                await asyncio.sleep(0.02)
                await q.put(b"\x03\x04" * 250)
                await q.put(None)

            cfg = config_store._coerce_config({
                "asr_chain": "doubao_ime,sf",
                "asr_mode": "priority",
                "sf_api_key": "sk-test",
            })
            with mock.patch.object(speech_engines, "asr_doubao_ime_stream", side_effect=_fail_stream), \
                 mock.patch.object(speech_engines, "asr_siliconflow", side_effect=_sf_ok):
                feed_t = asyncio.create_task(_feed())
                res = await speech_engines.run_asr_stream_pipeline(q, cfg)
                await feed_t
                return res

        txt2, eng2, status2 = asyncio.run(_run_priority_fallback())
        self.assertEqual(("现在几点了", "sf", "ok"), (txt2, eng2, status2))

        # 3. _is_streaming_asr_engine respects per-engine stream toggle & auc_turbo
        c_off = config_store._coerce_config({
            "doubao_asr_stream": False,
            "doubao_web_asr_stream": False,
            "xf_asr_stream": False,
        })
        self.assertTrue(speech_engines._is_streaming_asr_engine("doubao_ime", c_off))
        self.assertFalse(speech_engines._is_streaming_asr_engine("doubao", c_off))
        self.assertFalse(speech_engines._is_streaming_asr_engine("doubao_web", c_off))
        self.assertFalse(speech_engines._is_streaming_asr_engine("xf", c_off))
        self.assertFalse(speech_engines._is_streaming_asr_engine("sf", config_store.DEFAULT_CONFIG))
        c_turbo = config_store._coerce_config({"doubao_asr_resource": "volc.bigasr.auc_turbo"})
        self.assertFalse(speech_engines._is_streaming_asr_engine("doubao", c_turbo))

    def test_local_speech_config_stream_detection_and_webui(self):
        cfg = config_store._coerce_config({
            "asr_chain": "r1_speech,doubao_ime",
            "tts_chain": "local_tts,edge",
            "local_speech_url": "http://192.168.1.11:8099/",
            "local_asr_engine": "qwen3",
            "local_tts_engine": "suxin",
            "local_tts_stream": True,
            "local_timeout_s": 18,
        })
        self.assertEqual(["local", "doubao_ime"], cfg["asr_chain"])
        self.assertEqual(["local", "edge"], cfg["tts_chain"])
        self.assertEqual("http://192.168.1.11:8099", cfg["local_speech_url"])
        self.assertEqual("qwen3", cfg["local_asr_engine"])
        self.assertEqual("suxin", cfg["local_tts_engine"])
        self.assertEqual(18.0, cfg["local_timeout_s"])

        # Local ASR is always non-streaming
        self.assertFalse(speech_engines._is_streaming_asr_engine("local", cfg))

        # Local TTS streaming capability strictly depends on selected engine & probe cache
        speech_engines._LOCAL_PROBE_CACHE.clear()
        self.assertEqual("native", speech_engines.local_tts_stream_mode("suxin"))
        self.assertEqual("sentence", speech_engines.local_tts_stream_mode("melo"))
        self.assertEqual("none", speech_engines.local_tts_stream_mode("moss"))
        self.assertEqual("none", speech_engines.local_tts_stream_mode("edge"))
        self.assertEqual("native", speech_engines.local_tts_stream_mode("auto", {"tts_primary": "suxin"}))
        self.assertEqual("none", speech_engines.local_tts_stream_mode("auto", {"tts_primary": "moss"}))

        # edge is removed from local_tts_engine (coerced to auto) & local_tts_format supports wav
        c_edge = config_store._coerce_config({"local_tts_engine": "edge", "local_tts_format": "wav"})
        self.assertEqual("auto", c_edge["local_tts_engine"])
        self.assertEqual("wav", c_edge["local_tts_format"])

        self.assertTrue(speech_engines.is_tts_stream_enabled("local", cfg))
        cfg_moss = {**cfg, "local_tts_engine": "moss"}
        self.assertFalse(speech_engines.is_tts_stream_enabled("local", cfg_moss))
        speech_engines._LOCAL_PROBE_CACHE["http://192.168.1.11:8099"] = {"stream_endpoint": False, "config": {"tts_primary": "suxin"}}
        self.assertFalse(speech_engines.is_tts_stream_enabled("local", cfg))
        speech_engines._LOCAL_PROBE_CACHE.clear()

        import webui_html
        html = webui_html.GATEWAY_WEBUI_HTML
        for marker in (
            'id="local_speech_url"', 'id="local_asr_engine"', 'id="local_tts_engine"',
            'id="local_tts_format"', 'id="local_tts_voice"', 'id="local_tts_stream"', 'probeLocalSpeech',
        ):
            self.assertIn(marker, html)

    def test_doubao_web_qr_passport_flow(self):
        import time
        # 1. aidSign matches UTC-noon HMAC-SHA256 derivation & is deterministic
        ts1, sig1 = doubao_free.compute_passport_aid_sign("1072024", "/passport/web/get_qrcode/", "k1", now_ts=1700000000)
        ts2, sig2 = doubao_free.compute_passport_aid_sign("1072024", "/passport/web/get_qrcode/", "k1", now_ts=1700003600)
        self.assertEqual(ts1, ts2)
        self.assertEqual(sig1, sig2)
        self.assertEqual(64, len(sig1))

        # 2. Safe redirect URL guard
        self.assertTrue(doubao_free._is_safe_doubao_url("https://www.doubao.com/chat/"))
        self.assertTrue(doubao_free._is_safe_doubao_url("https://accounts.doubao.com/cb"))
        self.assertFalse(doubao_free._is_safe_doubao_url("http://www.doubao.com/"))
        self.assertFalse(doubao_free._is_safe_doubao_url("https://evil-doubao.com/"))
        self.assertFalse(doubao_free._is_safe_doubao_url("https://doubao.com.evil.com/"))

        # 3. Full mocked lifecycle: start -> scanned -> expired (auto-refresh) -> confirmed -> saved
        fake_png = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg=="
        states = iter([
            {"status": "scanned", "redirect_url": "", "error_code": 0, "description": ""},
            {"status": "expired", "redirect_url": "", "error_code": 0, "description": ""},
            {"status": "confirmed", "redirect_url": "https://www.doubao.com/chat/", "error_code": 0, "description": ""},
        ])
        async def fake_reg(client, cookies):
            cookies["ttreq"] = "tr1"
            return "1650000001", "1650000002"
        async def fake_ttwid(client, cookies):
            cookies["ttwid"] = "tw1"
        async def fake_qr(client, did, iid, cookies):
            return f"data:image/png;base64,{fake_png}", "tok_" + did, int(time.time()) + 60
        async def fake_check(client, did, iid, tok, cookies):
            res = next(states)
            if res["status"] == "confirmed":
                cookies["sessionid"] = "sess_qr_ok"
                cookies["sid_guard"] = "guard_qr_ok"
                cookies["uid_tt"] = "uid_qr_ok"
            return res
        async def fake_acct(client, did, iid, cookies):
            return "998877", "扫码测试用户"
        async def fake_launch(client, did, cookies):
            return "web_998877"

        with tempfile.TemporaryDirectory() as td:
            with mock.patch.dict(os.environ, {"GW_DATA_DIR": td}), \
                 mock.patch.object(doubao_free, "_qr_register_device", side_effect=fake_reg), \
                 mock.patch.object(doubao_free, "_qr_register_ttwid", side_effect=fake_ttwid), \
                 mock.patch.object(doubao_free, "_qr_fetch_qrcode", side_effect=fake_qr), \
                 mock.patch.object(doubao_free, "_qr_check_connect", side_effect=fake_check), \
                 mock.patch.object(doubao_free, "_qr_fetch_account_info", side_effect=fake_acct), \
                 mock.patch.object(doubao_free, "_qr_fetch_launch_web_id", side_effect=fake_launch):
                st = asyncio.run(doubao_free.start_web_qr_login())
                fid = st["flow_id"]
                self.assertEqual("pending", st["status"])
                self.assertTrue(st["qr_data_url"].startswith("data:image/png;base64,"))
                self.assertEqual(1, st["qr_version"])

                p1 = asyncio.run(doubao_free.poll_web_qr_login(fid))
                self.assertEqual("scanned", p1["status"])

                p2 = asyncio.run(doubao_free.poll_web_qr_login(fid))
                self.assertEqual("pending", p2["status"])
                self.assertTrue(p2.get("refreshed"))
                self.assertEqual(2, p2["qr_version"])

                p3 = asyncio.run(doubao_free.poll_web_qr_login(fid))
                self.assertEqual("success", p3["status"])
                self.assertTrue(p3["session"]["logged"])
                self.assertEqual("扫码测试用户", p3["session"]["nickname"])

                saved = doubao_free.load_web_session()
                self.assertIsNotNone(saved)
                self.assertEqual("sess_qr_ok", saved["cookies"]["sessionid"])
                self.assertEqual("web_998877", saved["web_id"])
                doubao_free.cancel_web_qr_login(fid)

        # 4. WebUI exposes QR primary, extension secondary, and manual import fallback
        import webui_html
        html = webui_html.GATEWAY_WEBUI_HTML
        for marker in (
            'id="tabDoubaoQr"', 'id="tabDoubaoExt"', 'id="paneDoubaoQr"', 'id="paneDoubaoExt"',
            'id="doubaoQrFrame"', 'id="webImportDetails"', 'startDoubaoQrLogin', 'jumpToDoubaoImport',
            '扫码登录豆包', '扩展同步（备选）', '兜底方式：手动导入豆包 Cookie',
        ):
            self.assertIn(marker, html)

    def test_ai_chat_stream_strips_cmd_with_comma_and_captures(self):
        app_mod = importlib.import_module("app")

        class _FakeResp:
            status_code = 200
            def __init__(self, lines):
                self._it = iter(lines)
            async def __aenter__(self):
                return self
            async def __aexit__(self, *a):
                return False
            async def aiter_lines(self):
                for ln in self._it:
                    yield ln

        class _FakeClient:
            def __init__(self, lines):
                self._lines = lines
            def stream(self, *a, **kw):
                return _FakeResp(self._lines)

        chunks = [
            "[CMD:book|晚安，",
            "妈妈睡前故事]",
            "好的，开始播放《晚安，妈妈睡前故事》。",
        ]
        sse_lines = [
            "data: " + json.dumps({"choices": [{"delta": {"content": c}}]}, ensure_ascii=False)
            for c in chunks
        ] + ["data: [DONE]"]

        cfg = {
            "ai_base_url": "https://api.example.com/v1",
            "ai_api_key": "sk-test",
            "ai_model": "gpt-test",
            "ai_prompt": "test",
            "chat_rounds": 2,
            "ai_temperature": 0.7,
            "ai_max_tokens": 128,
            "ai_backup_enabled": False,
        }

        async def _run():
            cmd_out = []
            sents = []
            with mock.patch.object(app_mod, "get_http_client", return_value=_FakeClient(sse_lines)):
                async for s in app_mod._ai_chat_stream("播放晚安，妈妈睡前故事。", "test-cmd-comma", cfg, cmd_out=cmd_out):
                    sents.append(s)
            return sents, cmd_out

        sents, cmd_out = asyncio.run(_run())
        self.assertEqual([], sents)
        self.assertEqual(1, len(cmd_out))
        self.assertEqual("BOOK", cmd_out[0]["route"])
        self.assertEqual("晚安，妈妈睡前故事", cmd_out[0]["query"])
        self.assertEqual("好的，开始播放《晚安，妈妈睡前故事》。", cmd_out[0]["text"])
        self.assertNotIn("]", cmd_out[0]["text"])


if __name__ == "__main__":
    unittest.main()
