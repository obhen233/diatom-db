package com.github.obhen233.common;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

/**
 * 配置加载：基于 {@link Properties}，支持默认值与按类型读取。
 */
public final class Config {

    private final Properties props = new Properties();

    public Config() {
    }

    public Config(Properties props) {
        this.props.putAll(props);
    }

    /** 从文件加载；文件不存在则返回空配置。 */
    public static Config load(Path path) throws IOException {
        Config cfg = new Config();
        if (path != null && Files.exists(path)) {
            try (InputStream in = Files.newInputStream(path)) {
                cfg.props.load(in);
            }
        }
        return cfg;
    }

    /** 保存到文件。 */
    public void save(Path path) throws IOException {
        FileUtil.ensureParent(path);
        try (OutputStream out = Files.newOutputStream(path)) {
            props.store(out, "diatom-db config");
        }
    }

    public String getString(String key, String def) {
        return props.getProperty(key, def);
    }

    public int getInt(String key, int def) {
        String v = props.getProperty(key);
        if (v == null) {
            return def;
        }
        try {
            return Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    public long getLong(String key, long def) {
        String v = props.getProperty(key);
        if (v == null) {
            return def;
        }
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    public boolean getBoolean(String key, boolean def) {
        String v = props.getProperty(key);
        if (v == null) {
            return def;
        }
        return Boolean.parseBoolean(v.trim());
    }

    public void set(String key, Object value) {
        props.setProperty(key, String.valueOf(value));
    }

    public boolean contains(String key) {
        return props.containsKey(key);
    }

    /** 全部键（P28 information_schema.system_config/global_variables 枚举用）。 */
    public java.util.Set<String> keys() {
        return props.stringPropertyNames();
    }

    /** 键值快照（P28 系统配置视图；非持久化键一并合并。返回副本，调用方可安全持有）。 */
    public java.util.Map<String, String> asMap() {
        java.util.TreeMap<String, String> copy = new java.util.TreeMap<>();
        for (String k : props.stringPropertyNames()) {
            copy.put(k, props.getProperty(k));
        }
        return copy;
    }
}
