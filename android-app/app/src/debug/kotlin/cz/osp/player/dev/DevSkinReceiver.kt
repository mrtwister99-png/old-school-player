package cz.osp.player.dev

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import cz.osp.player.App

/**
 * Jen debug build (src/debug): `osp-skin device` zapíše skin přes `adb run-as` do soukromé
 * složky aplikace a tímto broadcastem řekne, ať ho aplikace ověří a zobrazí.
 */
class DevSkinReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        (context.applicationContext as App).onDevSkinPushed()
    }

    companion object {
        const val ACTION = "cz.osp.player.dev.SKIN"
    }
}
