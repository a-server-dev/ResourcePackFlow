package com.eastcompany.eastsub.resourcePackFlow.api

import com.eastcompany.eastsub.resourcePackFlow.ResourcePackFlow
import org.bukkit.entity.Player
import java.io.File
import java.util.UUID

/** [ResourcePackFlowApi] の中身。ResourcePackFlow の onEnable で ServicesManager に登録する */
class ResourcePackFlowApiImpl(
    private val plugin: ResourcePackFlow
) : ResourcePackFlowApi {

    private val addons get() = plugin.resourcePackManager.addonPacks

    override fun getAddonIds(): List<String> = addons.listAddons().map { it.id }

    override fun isAddonEnabled(player: UUID, addonId: String): Boolean =
        addons.findAddon(addonId) != null && addons.isEnabled(player, addonId)

    override fun setAddonEnabled(player: UUID, addonId: String, enabled: Boolean, applyNow: Boolean): Boolean {
        if (addons.findAddon(addonId) == null) return false

        plugin.playerSettingsManager.setAddonChoice(player, addonId, enabled)
        addons.clearTemporary(player, addonId)

        if (applyNow) {
            plugin.server.getPlayer(player)?.let { send(it) }
        }
        return true
    }

    override fun setAddonTemporarily(player: Player, addonId: String, enabled: Boolean): Boolean {
        if (!player.isOnline || addons.findAddon(addonId) == null) return false

        addons.setTemporary(player.uniqueId, addonId, enabled)
        send(player)
        return true
    }

    override fun clearTemporaryAddons(player: Player, applyNow: Boolean): Boolean {
        val cleared = addons.clearTemporary(player.uniqueId)
        if (cleared && applyNow && player.isOnline) send(player)
        return cleared
    }

    override fun applyNow(player: Player): Boolean {
        if (!player.isOnline) return false
        val pack = File(plugin.dataFolder, "pack.zip")
        if (!pack.isFile || pack.length() <= 0L) return false
        return send(player)
    }

    /** パックを送る。メインスレッドでなければメインスレッドに移す (そのときは送り始めたとみなして true) */
    private fun send(player: Player): Boolean {
        if (plugin.server.isPrimaryThread) {
            return plugin.resourcePackManager.applyTo(player)
        }
        plugin.server.scheduler.runTask(plugin, Runnable {
            if (player.isOnline) plugin.resourcePackManager.applyTo(player)
        })
        return true
    }
}
