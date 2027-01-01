package app.xiaobuswipe;

import org.json.JSONException;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * 配置导入/导出的 JSON 编解码。
 *
 * <p>导出结构：外层为带格式标识的文档头（format / formatVersion / 应用版本 / 导出时间 /
 * 摘要），{@code config} 字段为 ConfigCodec 写出的完整偏好键值集合（全部按键方向绑定、
 * 距离、标签、插入文本、阈值与通用选项）。导入时把 {@code config} 交给 ConfigCodec.read
 * 还原为 Config，所有越界值 / 失效动作由 Config 统一归一。
 */
final class ConfigTransfer {
    static final String FORMAT = "xiaobuswipe-config";
    static final int FORMAT_VERSION = 1;
    static final String MIME = "application/json";

    private ConfigTransfer() {}

    static String encode(Config config, int versionCode, String versionName) {
        try {
            JSONObject root = new JSONObject();
            root.put("format", FORMAT);
            root.put("formatVersion", FORMAT_VERSION);
            root.put("app", "XiaoBu-Swipe");
            root.put("appVersion", versionName == null ? "" : versionName);
            root.put("versionCode", versionCode);
            root.put("exportedAt", new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US)
                    .format(new Date()));
            JSONObject prefs = new JSONObject();
            ConfigCodec.write(new ConfigCodec.Writer() {
                @Override public void putString(String key, String value) {
                    try {
                        prefs.put(key, value == null ? "" : value);
                    } catch (JSONException ignored) {}
                }
                @Override public void putInt(String key, int value) {
                    try {
                        prefs.put(key, value);
                    } catch (JSONException ignored) {}
                }
                @Override public void putBoolean(String key, boolean value) {
                    try {
                        prefs.put(key, value);
                    } catch (JSONException ignored) {}
                }
            }, config);
            root.put("config", prefs);
            root.put("summary", describe(config));
            return root.toString(2);
        } catch (JSONException e) {
            throw new IllegalStateException("encode failed", e);
        }
    }

    /** 解析并校验导入文本；格式非法或不受支持时抛出 IllegalArgumentException。 */
    static Config decode(String text) {
        if (text == null || text.trim().isEmpty()) {
            throw new IllegalArgumentException("配置内容为空");
        }
        JSONObject root;
        try {
            root = new JSONObject(text.trim());
        } catch (JSONException e) {
            throw new IllegalArgumentException("不是有效的 JSON 配置文本");
        }
        if (!FORMAT.equals(root.optString("format", ""))) {
            throw new IllegalArgumentException("不是 XiaoBu-Swipe 导出的配置文件");
        }
        int formatVersion = root.optInt("formatVersion", 0);
        if (formatVersion <= 0 || formatVersion > FORMAT_VERSION) {
            throw new IllegalArgumentException("配置格式版本不受支持（formatVersion="
                    + formatVersion + "）");
        }
        JSONObject prefs = root.optJSONObject("config");
        if (prefs == null) {
            throw new IllegalArgumentException("配置缺少 config 字段");
        }
        return ConfigCodec.read(new ConfigCodec.Reader() {
            @Override public String getString(String key, String fallback) {
                if (!prefs.has(key) || prefs.isNull(key)) return fallback;
                Object value = prefs.opt(key);
                if (value instanceof String) return (String) value;
                return value == null ? fallback : String.valueOf(value);
            }
            @Override public int getInt(String key, int fallback) {
                if (!prefs.has(key) || prefs.isNull(key)) return fallback;
                Object value = prefs.opt(key);
                if (value instanceof Number) return ((Number) value).intValue();
                try {
                    return Integer.parseInt(String.valueOf(value).trim());
                } catch (NumberFormatException ignored) {
                    return fallback;
                }
            }
            @Override public boolean getBoolean(String key, boolean fallback) {
                if (!prefs.has(key) || prefs.isNull(key)) return fallback;
                Object value = prefs.opt(key);
                if (value instanceof Boolean) return (Boolean) value;
                return "true".equalsIgnoreCase(String.valueOf(value).trim());
            }
        });
    }

    /** 供导入确认弹窗与导出预览展示的摘要。 */
    static String describe(Config config) {
        if (config == null) return "空配置";
        int bindings = 0;
        int texts = 0;
        for (int i = 0; i < 26; i++) {
            for (int dir = 0; dir < Config.DIR_COUNT; dir++) {
                if (config.qwertyDirActions[i][dir] != Config.ACTION_NONE) bindings++;
                if (!Config.normalizeInsertedText(config.qwertyDirTexts[i][dir]).isEmpty()) texts++;
            }
        }
        for (int digit = 2; digit <= 9; digit++) {
            for (int dir = 0; dir < Config.DIR_COUNT; dir++) {
                if (config.t9DirActions[digit][dir] != Config.ACTION_NONE) bindings++;
                if (!Config.normalizeInsertedText(config.t9DirTexts[digit][dir]).isEmpty()) texts++;
            }
        }
        for (int i = 0; i < Config.SPECIAL_KEYS.length; i++) {
            for (int dir = 0; dir < Config.DIR_COUNT; dir++) {
                if (config.specialDirActions[i][dir] != Config.ACTION_NONE) bindings++;
                if (!Config.normalizeInsertedText(config.specialDirTexts[i][dir]).isEmpty()) texts++;
            }
        }
        return bindings + " 处方向绑定 · " + texts + " 项插入文本 · 26 键阈值 "
                + config.thresholdDp + "dp / 九宫格阈值 " + config.t9ThresholdDp + "dp";
    }
}
