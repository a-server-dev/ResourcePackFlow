package com.eastcompany.eastsub.resourcePackFlow.command

import com.eastcompany.eastsub.resourcePackFlow.ResourcePackFlow
import com.eastcompany.eastsub.resourcePackFlow.config.AutoApplyMode
import org.bukkit.ChatColor
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player

/**
 * /resourcepack safe <apply|noaddons|skip|manual>
 *
 * 読み込み中に切断された人へ出す確認メッセージのボタン用（補完には出さない）。
 */
class SafeLoadCommand(
    private val plugin: ResourcePackFlow
) {

    fun execute(sender: CommandSender, args: Array<out String>) {
        if (sender !is Player) {
            sender.sendMessage("${ChatColor.RED}このコマンドはプレイヤーのみ実行できます。")
            return
        }

        when (args.getOrNull(1)?.lowercase()) {
            "apply" -> {
                // 記録は読み込みに成功した時点で消える。また落ちたら次回も確認する
                plugin.resourcePackManager.applyTo(sender)
            }

            "noaddons" -> {
                val manager = plugin.resourcePackManager.addonPacks
                val turnedOff = manager.enabledAddons(sender.uniqueId)

                turnedOff.forEach {
                    plugin.playerSettingsManager.setAddonChoice(sender.uniqueId, it.id, false)
                    manager.clearTemporary(sender.uniqueId, it.id)
                }

                if (turnedOff.isNotEmpty()) {
                    val names = turnedOff.joinToString(", ") {
                        ChatColor.translateAlternateColorCodes('&', plugin.addonSettingsManager.get(it.id).name)
                    }
                    sender.sendMessage("${ChatColor.YELLOW}[リソースパック] アドオンをOFFにしました: ${ChatColor.WHITE}$names")
                    sender.sendMessage("${ChatColor.GRAY}/rpf setting のアドオンページで、いつでもONに戻せます。")
                }

                plugin.resourcePackManager.applyTo(sender)
            }

            "skip" -> {
                sender.sendMessage("${ChatColor.YELLOW}[リソースパック] 今回はリソースパックを読み込みません。")
                sender.sendMessage("${ChatColor.GRAY}読み込むときは /rpf apply を実行してください。")
            }

            "manual" -> {
                plugin.playerSettingsManager.setAutoApply(sender.uniqueId, AutoApplyMode.MESSAGE)
                plugin.playerSettingsManager.setPackLoadInterrupted(sender.uniqueId, false)

                sender.sendMessage("${ChatColor.YELLOW}[リソースパック] ログイン時の自動適用をやめました。")
                sender.sendMessage("${ChatColor.GRAY}これからはログイン時に適用ボタンが表示されます。/rpf setting で戻せます。")
            }

            else -> {
                sender.sendMessage("${ChatColor.RED}[リソースパック] 使い方: /rpf safe <apply|noaddons|skip|manual>")
            }
        }
    }
}
