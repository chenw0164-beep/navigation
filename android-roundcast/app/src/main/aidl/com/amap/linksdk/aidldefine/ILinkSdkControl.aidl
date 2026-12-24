package com.amap.linksdk.aidldefine;

import com.amap.linksdk.aidldefine.ILinkSdkCallback;

interface ILinkSdkControl {
    String authenticate();

    String execute(String param);

    boolean registerListener(ILinkSdkCallback callback);

    boolean unregisterListener(ILinkSdkCallback callback);

    boolean ping();
}
