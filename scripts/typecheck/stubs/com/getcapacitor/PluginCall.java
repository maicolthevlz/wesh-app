package com.getcapacitor;

import androidx.annotation.Nullable;

/** Signature stub copied from Capacitor 8 PluginCall.java for type checking only. */
public class PluginCall {
    public void resolve(JSObject data) {}
    public void resolve() {}
    public void reject(String msg, String code, Exception ex, JSObject data) {}
    public void reject(String msg, Exception ex, JSObject data) {}
    public void reject(String msg, String code, JSObject data) {}
    public void reject(String msg, String code, Exception ex) {}
    public void reject(String msg, JSObject data) {}
    public void reject(String msg, Exception ex) {}
    public void reject(String msg, String code) {}
    public void reject(String msg) {}
    public String getString(String name) { return null; }
    public String getString(String name, @Nullable String defaultValue) { return null; }
    public Integer getInt(String name) { return null; }
    public Double getDouble(String name) { return null; }
    public Integer getInt(String name, @Nullable Integer defaultValue) { return null; }
    public Boolean getBoolean(String name) { return null; }
    public Boolean getBoolean(String name, @Nullable Boolean defaultValue) { return null; }
    public JSObject getObject(String name) { return null; }
    public JSObject getObject(String name, JSObject defaultValue) { return null; }
    public JSArray getArray(String name) { return null; }
    public JSObject getData() { return null; }
    public void setKeepAlive(Boolean keepAlive) {}
}
