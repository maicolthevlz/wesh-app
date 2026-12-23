package com.getcapacitor;

import android.content.Context;
import android.content.Intent;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;

/** Signature stub copied from Capacitor 8 Plugin.java for type checking only. Bodies never run. */
public class Plugin {
    protected Bridge bridge;
    protected AppCompatActivity activity;
    protected Context context;
    public void load() {}
    public Context getContext() { return context; }
    public AppCompatActivity getActivity() { return activity; }
    public Bridge getBridge() { return bridge; }
    public void startActivityForResult(PluginCall call, Intent intent, String callbackName) {}
    protected void requestPermissionForAlias(@NonNull String alias, @NonNull PluginCall call, @NonNull String callbackName) {}
    protected void requestPermissionForAliases(@NonNull String[] aliases, @NonNull PluginCall call, @NonNull String callbackName) {}
    public PermissionState getPermissionState(String alias) { throw new UnsupportedOperationException(); }
    protected void notifyListeners(String eventName, JSObject data, boolean retainUntilConsumed) {}
    protected void notifyListeners(String eventName, JSObject data) {}
    protected boolean hasListeners(String eventName) { return false; }
    protected void handleOnStart() {}
    protected void handleOnRestart() {}
    protected void handleOnResume() {}
    protected void handleOnPause() {}
    protected void handleOnStop() {}
    protected void handleOnDestroy() {}
    protected void handleOnNewIntent(Intent intent) {}
}
