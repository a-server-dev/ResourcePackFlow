package com.eastcompany.eastsub.resourcePackFlow.listener

import com.eastcompany.eastsub.resourcePackFlow.ResourcePackFlow
import com.eastcompany.eastsub.resourcePackFlow.pack.AddonPackManager
import net.md_5.bungee.api.ChatColor
import net.md_5.bungee.api.chat.ClickEvent
import net.md_5.bungee.api.chat.ComponentBuilder
import net.md_5.bungee.api.chat.HoverEvent
import net.md_5.bungee.api.chat.hover.content.Text
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerResourcePackStatusEvent
import org.bukkit.event.player.PlayerResourcePackStatusEvent.Status
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * リソースパックの読み込み中に切断された人（クラッシュの疑い）を記録する。
 *
 * クライアントはパックごとに ACCEPTED → DOWNLOADED → SUCCESSFULLY_LOADED と報告してくる。
 * DOWNLOADED の後、SUCCESSFULLY_LOADED が来ないまま切断されたら「読み込み中に落ちた」とみなし、
 * 次に入ったときは自動で送らずに確認する（自分で抜けただけの人もいるので、勝手に設定は変えない）。
 */
class PackLoadMonitor(
    private val plugin: ResourcePackFlow
) : Listener {

    /** プレイヤー → ダウンロード済みだが、読み込み完了の報告がまだないパック */
    private val loading = ConcurrentHashMap<UUID, MutableSet<UUID>>()

    @EventHandler(priority = EventPriority.MONITOR)
    fun onStatus(event: PlayerResourcePackStatusEvent) {
        val packId = event.id
        if (!isOwnPack(packId)) return

        val playerId = event.player.uniqueId

        when (event.status) {
            Status.DOWNLOADED -> {
                loading.computeIfAbsent(playerId) { ConcurrentHashMap.newKeySet() }.add(packId)
            }

            Status.SUCCESSFULLY_LOADED -> {
                loading[playerId]?.remove(packId)

                // 本体まで読み込めたなら、前回の記録は消す
                if (packId == AddonPackManager.BASE_PACK_UUID) {
                    plugin.playerSettingsManager.setPackLoadInterrupted(playerId, false)
                }
            }

            // ACCEPTED はまだダウンロード中なので何もしない
            Status.ACCEPTED -> Unit

            // 失敗・拒否は「落ちた」わけではないので、待ちから外すだけ
            else -> loading[playerId]?.remove(packId)
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onQuit(event: PlayerQuitEvent) {
        val player = event.player
        val pending = loading.remove(player.uniqueId)

        if (pending.isNullOrEmpty()) return

        plugin.playerSettingsManager.setPackLoadInterrupted(player.uniqueId, true)
        plugin.logger.info(
            "${player.name} がリソースパックの読み込み中に切断しました。次回ログイン時は適用前に確認します。"
        )
    }

    private fun isOwnPack(packId: UUID): Boolean =
        packId == AddonPackManager.BASE_PACK_UUID ||
                plugin.resourcePackManager.addonPacks.listAddons().any { it.packUuid == packId }

    companion object {

        /** 自動適用の代わりに出す確認メッセージ */
        fun sendPrompt(plugin: ResourcePackFlow, player: Player) {
            val hasEnabledAddons =
                plugin.resourcePackManager.addonPacks.enabledAddons(player.uniqueId).isNotEmpty()

            player.sendMessage("")
            player.sendMessage(
                "${ChatColor.GOLD}[リソースパック] ${ChatColor.YELLOW}前回、リソースパックの読み込み中に切断されました。"
            )
            player.sendMessage(
                "${ChatColor.GRAY}ゲームが落ちた場合は、下から読み込み方を選んでください。"
            )

            val builder = ComponentBuilder()

            builder.button("[そのまま適用]", ChatColor.GREEN, "apply", "いつも通りリソースパックを読み込みます")

            if (hasEnabledAddons) {
                builder.append("  ").reset()
                builder.button(
                    "[アドオンをすべてOFFにして適用]", ChatColor.AQUA, "noaddons",
                    "追加パックをすべてOFFにしてから、基本パックだけ読み込みます\n/rpf setting でいつでもONに戻せます"
                )
            }

            builder.append("  ").reset()
            builder.button("[今回は適用しない]", ChatColor.GRAY, "skip", "今回は読み込みません\n次に入ったときも、もう一度確認します")

            builder.append("  ").reset()
            builder.button(
                "[自動適用をやめる]", ChatColor.RED, "manual",
                "これからはログイン時に自動で読み込まず、\n適用ボタンのメッセージだけを出します"
            )

            player.spigot().sendMessage(*builder.create())
            player.sendMessage("")
        }

        private fun ComponentBuilder.button(label: String, color: ChatColor, action: String, hover: String) {
            append(label)
                .color(color)
                .bold(true)
                .event(ClickEvent(ClickEvent.Action.RUN_COMMAND, "/resourcepack safe $action"))
                .event(HoverEvent(HoverEvent.Action.SHOW_TEXT, Text(hover)))
        }
    }
}
