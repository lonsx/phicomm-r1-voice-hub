package com.r1.hub.ops;

import com.r1.hub.J;
import com.r1.hub.L;
import com.r1.hub.net.Ed25519;
import com.r1.hub.net.TlsHttp;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 实时天气查询（weather.query）：
 * 1. 若用户启用了和风天气（weather.enabled=true），优先使用 Ed25519 JWT 认证
 *    （weather.kid + weather.projectId/iss + weather.privateKey 或 weather.privateKeyPath），
 *    未配置 JWT 时回退传统 API Key（weather.key）；
 * 2. 若未启用和风或和风返回异常，自动回退 Open-Meteo 与 wttr.in 免费实时天气接口。
 */
public final class WeatherAgent {

    private WeatherAgent() { }

    public static void install(OpRouter r) {
        r.register("weather.query", new OpRouter.Handler() {
            @Override
            public JSONObject handle(String op, JSONObject args) {
                String city = args.optString("city", "").trim();
                if (city.isEmpty()) {
                    city = ConfigAgent.str("weather.city", "").trim();
                }
                if (city.isEmpty()) city = "北京";
                int dayOffset = args.optInt("dayOffset", 0);
                if (dayOffset < 0) dayOffset = 0;
                if (dayOffset > 2) dayOffset = 2;

                String source = "";
                String spoken = "";

                if (ConfigAgent.getBool("weather.enabled")) {
                    String jwt = tryBuildQWeatherJwt();
                    if (!jwt.isEmpty()) {
                        spoken = queryQWeather(city, dayOffset, "", jwt);
                        if (!spoken.isEmpty()) source = "qweather-jwt";
                    }
                    if (spoken.isEmpty()) {
                        String key = ConfigAgent.str("weather.key", "").trim();
                        if (!key.isEmpty()) {
                            spoken = queryQWeather(city, dayOffset, key, "");
                            if (!spoken.isEmpty()) source = "qweather";
                        }
                    }
                }
                if (spoken.isEmpty()) {
                    spoken = queryOpenMeteo(city, dayOffset);
                    if (!spoken.isEmpty()) source = "open-meteo";
                }
                if (spoken.isEmpty()) {
                    spoken = queryWttr(city);
                    if (!spoken.isEmpty()) source = "wttr";
                }
                if (spoken.isEmpty()) {
                    return J.err("", "E_WEATHER_FAIL", "暂时无法获取 " + city + " 天气，请检查网络或天气配置");
                }
                JSONObject d = J.obj();
                J.put(d, "city", city);
                J.put(d, "dayOffset", Integer.valueOf(dayOffset));
                J.put(d, "source", source);
                J.put(d, "spoken", spoken);
                return J.ok("", d);
            }
        });
    }

    /** 构造和风 Ed25519 JWT；缺少任一必要项或私钥解析失败时返回空串 */
    static String tryBuildQWeatherJwt() {
        String kid = ConfigAgent.str("weather.kid", "").trim();
        String projectId = ConfigAgent.str("weather.projectId", "").trim();
        String iss = ConfigAgent.str("weather.iss", "").trim();
        String sub = !projectId.isEmpty() ? projectId : iss;
        if (kid.isEmpty() || sub.isEmpty()) return "";
        String rawKey = ConfigAgent.str("weather.privateKey", "").trim();
        if (rawKey.isEmpty()) {
            String keyPath = ConfigAgent.str("weather.privateKeyPath", "").trim();
            if (!keyPath.isEmpty()) rawKey = readKeyFile(keyPath);
        }
        if (rawKey.isEmpty()) return "";
        byte[] seed = Ed25519.parseSeed(rawKey);
        if (seed == null) {
            L.w("[weather] 和风 Ed25519 私钥格式无法解析（支持 PKCS#8 PEM / Base64 / 64 位 Hex）");
            return "";
        }
        try {
            return Ed25519.buildQWeatherJwt(kid, sub, seed, System.currentTimeMillis() / 1000L);
        } catch (Throwable t) {
            L.w("[weather] 生成和风 JWT 失败: " + t.getMessage());
            return "";
        }
    }

    private static String readKeyFile(String path) {
        File f = new File(path);
        if (!f.exists() || !f.isFile() || f.length() <= 0 || f.length() > 16384L) return "";
        FileInputStream fis = null;
        try {
            fis = new FileInputStream(f);
            ByteArrayOutputStream bos = new ByteArrayOutputStream((int) f.length());
            byte[] buf = new byte[1024];
            int n;
            while ((n = fis.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), "UTF-8").trim();
        } catch (Throwable t) {
            L.w("[weather] 读取私钥文件失败: " + t.getMessage());
            return "";
        } finally {
            if (fis != null) try { fis.close(); } catch (Throwable ignore) { }
        }
    }

    private static String queryQWeather(String city, int dayOffset, String key, String jwt) {
        try {
            String host = ConfigAgent.str("weather.url", "https://devapi.qweather.com").trim();
            if (host.isEmpty()) host = "https://devapi.qweather.com";
            if (!host.startsWith("http://") && !host.startsWith("https://")) host = "https://" + host;
            while (host.endsWith("/")) host = host.substring(0, host.length() - 1);

            final Map<String, String> headers;
            final String keyQuery;
            if (jwt != null && !jwt.isEmpty()) {
                headers = new HashMap<String, String>();
                headers.put("Authorization", "Bearer " + jwt);
                keyQuery = "";
            } else {
                headers = null;
                keyQuery = "&key=" + TlsHttp.urlEnc(key);
            }

            // GeoAPI 与 Weather API 共用自定义 Host（新控制台），老域名需走 geoapi.qweather.com/v2/city/lookup
            String geoHost = host.contains("devapi.qweather.com")
                    ? host.replace("devapi.qweather.com", "geoapi.qweather.com")
                    : host;
            String geoPath = geoHost.contains("geoapi.qweather.com")
                    ? "/v2/city/lookup?location="
                    : "/geo/v2/city/lookup?location=";
            String geoUrl = geoHost + geoPath + TlsHttp.urlEnc(city) + keyQuery;
            TlsHttp.Resp gr = TlsHttp.get(geoUrl, headers, "", false);
            JSONObject gJson = new JSONObject(gr.text());
            if (!"200".equals(gJson.optString("code", ""))) {
                L.w("[weather] 和风 Geo 失败: " + gr.code + " body=" + gr.text());
                return "";
            }
            JSONArray locs = gJson.optJSONArray("location");
            if (locs == null || locs.length() == 0) return "";
            JSONObject loc = locs.optJSONObject(0);
            String locId = loc.optString("id", "");
            String locName = loc.optString("name", city);
            if (locId.isEmpty()) return "";

            final String d3Url = host + "/v7/weather/3d?location=" + TlsHttp.urlEnc(locId) + keyQuery;
            final String nowUrl = host + "/v7/weather/now?location=" + TlsHttp.urlEnc(locId) + keyQuery;
            Future<TlsHttp.Resp> nowFuture = null;
            if (dayOffset == 0) {
                nowFuture = MusicAgent.submitSharedIo(new Callable<TlsHttp.Resp>() {
                    @Override
                    public TlsHttp.Resp call() throws Exception {
                        return TlsHttp.get(nowUrl, headers, "", false);
                    }
                });
            }
            TlsHttp.Resp d3r = TlsHttp.get(d3Url, headers, "", false);
            JSONObject d3Json = new JSONObject(d3r.text());
            if (!"200".equals(d3Json.optString("code", ""))) {
                if (nowFuture != null) nowFuture.cancel(true);
                L.w("[weather] 和风 3d 失败: " + d3r.code + " body=" + d3r.text());
                return "";
            }
            JSONArray daily = d3Json.optJSONArray("daily");
            if (daily == null || daily.length() == 0) {
                if (nowFuture != null) nowFuture.cancel(true);
                return "";
            }
            JSONObject day = daily.optJSONObject(Math.min(dayOffset, daily.length() - 1));
            if (day == null) {
                if (nowFuture != null) nowFuture.cancel(true);
                return "";
            }

            String nowTemp = "";
            if (nowFuture != null) {
                try {
                    TlsHttp.Resp nr = nowFuture.get(4000L, TimeUnit.MILLISECONDS);
                    JSONObject nj = new JSONObject(nr.text());
                    JSONObject nowObj = "200".equals(nj.optString("code", "")) ? nj.optJSONObject("now") : null;
                    if (nowObj != null) nowTemp = nowObj.optString("temp", "");
                } catch (Throwable ignore) {
                    nowFuture.cancel(true);
                }
            }
            String textDay = day.optString("textDay", "");
            String tMin = day.optString("tempMin", "");
            String tMax = day.optString("tempMax", "");
            String windDir = day.optString("windDirDay", "");
            String windScale = day.optString("windScaleDay", "");
            StringBuilder sb = new StringBuilder();
            sb.append(locName).append(dayLabel(dayOffset)).append(textDay);
            if (!nowTemp.isEmpty()) sb.append("，当前").append(nowTemp).append("度");
            if (!tMin.isEmpty() && !tMax.isEmpty()) {
                sb.append("，最高").append(tMax).append("度，最低").append(tMin).append("度");
            }
            if (!windDir.isEmpty()) {
                sb.append("，").append(windDir);
                if (!windScale.isEmpty()) sb.append(windScale).append("级");
            }
            return sb.toString();
        } catch (Throwable t) {
            L.w("[weather] 和风查询异常: " + t.getMessage());
            return "";
        }
    }

    static String queryOpenMeteo(String city, int dayOffset) {
        try {
            JSONObject first = geocodeOpenMeteo(city);
            if (first == null && city.length() > 2 &&
                    (city.endsWith("市") || city.endsWith("县") || city.endsWith("区"))) {
                first = geocodeOpenMeteo(city.substring(0, city.length() - 1));
            }
            if (first == null) return "";
            double lat = first.optDouble("latitude", Double.NaN);
            double lon = first.optDouble("longitude", Double.NaN);
            String resolvedName = first.optString("name", city);
            if (Double.isNaN(lat) || Double.isNaN(lon)) return "";

            // Open-Meteo 原生支持 HTTP；R1 系统为 Android 5.1.1，缺少 Let's Encrypt ISRG Root X1，
            // 走 http:// 可直接避免 CertPathValidatorException 与额外 TLS 握手耗时
            String fcUrl = "http://api.open-meteo.com/v1/forecast?latitude=" + lat
                    + "&longitude=" + lon
                    + "&current=temperature_2m,weather_code"
                    + "&daily=weather_code,temperature_2m_max,temperature_2m_min"
                    + "&timezone=Asia%2FShanghai&forecast_days=3";
            TlsHttp.Resp fr = TlsHttp.get(fcUrl, null, "", false);
            JSONObject fj = new JSONObject(fr.text());
            return formatOpenMeteoResponse(resolvedName, dayOffset, fj);
        } catch (Throwable t) {
            L.w("[weather] Open-Meteo 查询失败: " + t.getMessage());
            return "";
        }
    }

    private static JSONObject geocodeOpenMeteo(String city) throws Exception {
        String geoUrl = "http://geocoding-api.open-meteo.com/v1/search?name="
                + TlsHttp.urlEnc(city) + "&count=1&language=zh";
        TlsHttp.Resp gr = TlsHttp.get(geoUrl, null, "", false);
        JSONObject gj = new JSONObject(gr.text());
        JSONArray res = gj.optJSONArray("results");
        if (res == null || res.length() == 0) return null;
        return res.optJSONObject(0);
    }

    public static String formatOpenMeteoResponse(String cityName, int dayOffset, JSONObject fj) {
        if (fj == null) return "";
        JSONObject daily = fj.optJSONObject("daily");
        if (daily == null) return "";
        JSONArray codes = daily.optJSONArray("weather_code");
        JSONArray tMaxArr = daily.optJSONArray("temperature_2m_max");
        JSONArray tMinArr = daily.optJSONArray("temperature_2m_min");
        if (codes == null || tMaxArr == null || tMinArr == null || codes.length() == 0) return "";
        int idx = Math.max(0, Math.min(dayOffset, codes.length() - 1));
        String desc = wmoToCn(codes.optInt(idx, -1));
        long tMax = Math.round(doubleAt(tMaxArr, idx));
        long tMin = Math.round(doubleAt(tMinArr, idx));

        StringBuilder sb = new StringBuilder();
        sb.append(cityName).append(dayLabel(dayOffset)).append(desc);
        if (idx == 0) {
            JSONObject cur = fj.optJSONObject("current");
            if (cur != null && cur.has("temperature_2m")) {
                sb.append("，当前").append(Math.round(doubleOf(cur.opt("temperature_2m")))).append("度");
            }
        }
        sb.append("，最高").append(tMax).append("度，最低").append(tMin).append("度");
        return sb.toString();
    }

    private static double doubleAt(JSONArray arr, int idx) {
        return arr == null ? 0.0 : doubleOf(arr.opt(idx));
    }

    private static double doubleOf(Object v) {
        if (v instanceof Number) return ((Number) v).doubleValue();
        try { return v == null ? 0.0 : Double.parseDouble(String.valueOf(v)); }
        catch (Throwable ignore) { return 0.0; }
    }

    private static String queryWttr(String city) {
        try {
            String url = "http://wttr.in/" + TlsHttp.urlEnc(city) + "?format=%25l%3A+%25C+%25t&lang=zh-cn";
            TlsHttp.Resp r = TlsHttp.get(url, null, "", true);
            if (r.code == 200) {
                String txt = r.text().replace("+", "").replace("°C", "度").trim();
                if (!txt.isEmpty() && !txt.startsWith("<")) return txt;
            }
        } catch (Throwable t) {
            L.w("[weather] wttr 查询失败: " + t.getMessage());
        }
        return "";
    }

    private static String dayLabel(int dayOffset) {
        if (dayOffset == 1) return "明天";
        if (dayOffset == 2) return "后天";
        return "今天";
    }

    public static String wmoToCn(int code) {
        switch (code) {
            case 0: return "晴";
            case 1: return "晴间多云";
            case 2: return "多云";
            case 3: return "阴";
            case 45:
            case 48: return "有雾";
            case 51:
            case 53:
            case 55: return "毛毛雨";
            case 56:
            case 57: return "冻雨";
            case 61: return "小雨";
            case 63: return "中雨";
            case 65: return "大雨";
            case 66:
            case 67: return "冻雨";
            case 71: return "小雪";
            case 73: return "中雪";
            case 75: return "大雪";
            case 77: return "雪粒";
            case 80:
            case 81: return "阵雨";
            case 82: return "强阵雨";
            case 85:
            case 86: return "阵雪";
            case 95:
            case 96:
            case 99: return "雷阵雨";
            default: return "多云";
        }
    }
}
