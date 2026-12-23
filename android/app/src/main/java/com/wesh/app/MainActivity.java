package com.wesh.app;

import android.os.Bundle;
import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(WeshProfilePlugin.class);
        registerPlugin(WeshDiscoveryPlugin.class);
        registerPlugin(WeshBluetoothPlugin.class);
        registerPlugin(WeshChatPlugin.class);
        registerPlugin(WeshNexusPlugin.class);
        registerPlugin(WeshZonesPlugin.class);
        registerPlugin(WeshGuestPlugin.class);
        registerPlugin(WeshPocketPlugin.class);
        registerPlugin(WeshSafePlugin.class);
        registerPlugin(WeshLinkPlugin.class);
        registerPlugin(WeshPowerPlugin.class);
        registerPlugin(WeshBackupPlugin.class);
        registerPlugin(WeshEverywherePlugin.class);
        registerPlugin(WeshAccountPlugin.class);
        registerPlugin(WeshAdsPlugin.class);
        super.onCreate(savedInstanceState);
    }
}
