package com.example.twitchkeeper

import android.webkit.JavascriptInterface

/**
 * 供 assets/twitch_inject.js 调用的 Native 桥接接口。
 * JS 中通过 window.TwitchKeeperBridge.xxx(...) 调用。
 */
class TwitchJsBridge(
    private val onStatus: (String) -> Unit,
    private val onRequestReload: (String) -> Unit,
    private val onDropClaimed: (String) -> Unit,
    private val onDropsSummary: (String) -> Unit = {}
) {
    @JavascriptInterface
    fun reportStatus(message: String) {
        onStatus(message)
    }

    @JavascriptInterface
    fun requestReload(reason: String) {
        onRequestReload(reason)
    }

    @JavascriptInterface
    fun notifyDropClaimed(detail: String) {
        onDropClaimed(detail)
    }

    @JavascriptInterface
    fun reportDropsSummary(jsonArray: String) {
        onDropsSummary(jsonArray)
    }
}
