package com.eastcompany.eastsub.resourcePackFlow.command

import com.eastcompany.eastsub.resourcePackFlow.ResourcePackFlow
import com.eastcompany.eastsub.resourcePackFlow.pack.PackHost
import com.eastcompany.eastsub.resourcePackFlow.pack.PackHostMode
import net.md_5.bungee.api.chat.ClickEvent
import net.md_5.bungee.api.chat.HoverEvent
import net.md_5.bungee.api.chat.TextComponent
import net.md_5.bungee.api.chat.hover.content.Text
import org.bukkit.ChatColor
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player

/**
 * /resourcepack host       : 本体と追加パックを、今どこ (PlugWiki か自分の Web サーバー) から配っているかを見せる
 * /resourcepack host send  : PlugWiki へ今すぐ送り直す
 * /resourcepack host mode <plugwiki|self> : 配り方を変える (config.yml の pack-host)
 */
class PackHostCommand(
    private val plugin: ResourcePackFlow
) {

    companion object {
        const val PERMISSION = "resourcepackflow.host"
    }

    fun execute(sender: CommandSender, args: Array<out String>) {
        if (!sender.hasPermission(PERMISSION)) {
            sender.sendMessage("${ChatColor.RED}このコマンドを実行する権限がありません。")
            return
        }

        val host = plugin.packHost

        if (args.getOrNull(1).equals("mode", ignoreCase = true)) {
            val next = PackHostMode.parse(args.getOrNull(2))
            if (next == null) {
                sender.sendMessage("${ChatColor.YELLOW}今の配り方: ${ChatColor.WHITE}${host.mode.configValue} ${ChatColor.GRAY}(${host.mode.label})")
                PackHostMode.entries.forEach {
                    sender.sendMessage("${ChatColor.GRAY}  /resourcepack host mode ${it.configValue} ${ChatColor.DARK_GRAY}… ${it.label}")
                }
                return
            }
            host.changeMode(next)
            sender.sendMessage("${ChatColor.GREEN}[配信] 配り方を「${next.label}」にしました。${ChatColor.GRAY}(次にパックを送るときから)")
            return
        }

        if (args.getOrNull(1).equals("send", ignoreCase = true)) {
            if (host.mode == PackHostMode.SELF) {
                sender.sendMessage("${ChatColor.YELLOW}[配信] pack-host が self なので、PlugWiki には送りません。")
                return
            }
            host.syncSoon(force = true)
            sender.sendMessage("${ChatColor.YELLOW}[配信] PlugWiki への送信を始めました。結果はサーバーのログと /resourcepack host で確かめてください。")
            return
        }

        // SHA-1 の計算がある (初回は大きなファイルを読む) ので、裏で調べてから見せる
        plugin.server.scheduler.runTaskAsynchronously(plugin, Runnable {
            val statuses = host.status()
            plugin.server.scheduler.runTask(plugin, Runnable { show(sender, statuses) })
        })
    }

    private fun show(sender: CommandSender, statuses: List<com.eastcompany.eastsub.resourcePackFlow.pack.PackHostStatus>) {
        val host = plugin.packHost
        val selfRoot = plugin.configManager.publicUrl.trimEnd('/')

        sender.sendMessage("${ChatColor.GOLD}===== リソースパックの配り方 =====")
        sender.sendMessage("${ChatColor.GRAY}設定 pack-host: ${ChatColor.WHITE}${host.mode.configValue} ${ChatColor.GRAY}(${host.mode.label})")
        if (host.mode != PackHostMode.SELF) {
            val reason = host.unavailableReasonOf(plugin.wiki)
            if (reason == null) {
                sender.sendMessage("${ChatColor.GRAY}PlugWiki: ${ChatColor.GREEN}zip を配る機能あり")
            } else {
                sender.sendMessage("${ChatColor.GRAY}PlugWiki: ${ChatColor.RED}使えない ${ChatColor.GRAY}($reason)")
            }
        }

        for (s in statuses) {
            val selfPath = if (s.fileName == PackHost.BASE_FILE) "pack.zip" else "addons/${s.file.name}"
            val (source, url) = if (s.hosted != null) {
                // 署名の無い URL (置き場所)。プレイヤーには、送るたびに一人ずつの一時的な URL を作って渡す
                "${ChatColor.GREEN}PlugWiki ${ChatColor.DARK_GRAY}(プレイヤーには一人ずつ一時的な URL を渡す)" to s.hosted.url
            } else {
                "${ChatColor.YELLOW}自分の Web サーバー" to "$selfRoot/$selfPath"
            }

            sender.sendMessage("")
            sender.sendMessage("${ChatColor.AQUA}${s.label} ${ChatColor.DARK_GRAY}(${s.fileName}) ${ChatColor.GRAY}→ $source")
            if (s.reason != null) {
                sender.sendMessage("${ChatColor.GRAY}  理由: ${ChatColor.WHITE}${s.reason}")
            }
            sendUrl(sender, url)
            sender.sendMessage("${ChatColor.GRAY}  SHA-1: ${ChatColor.WHITE}${s.sha1 ?: "-"}")
        }

        if (host.mode != PackHostMode.SELF) {
            sender.sendMessage("")
            sender.sendMessage("${ChatColor.DARK_GRAY}PlugWiki 側の一覧は /plugwiki downloads。今すぐ送り直すには /resourcepack host send")
        }
        sender.sendMessage("${ChatColor.DARK_GRAY}配り方を変えるには /resourcepack host mode <plugwiki|self>")
    }

    private fun sendUrl(sender: CommandSender, url: String) {
        if (sender !is Player) {
            sender.sendMessage("${ChatColor.GRAY}  URL: ${ChatColor.WHITE}$url")
            return
        }
        val line = TextComponent(*TextComponent.fromLegacyText("${ChatColor.GRAY}  URL: ${ChatColor.WHITE}$url")).apply {
            clickEvent = ClickEvent(ClickEvent.Action.COPY_TO_CLIPBOARD, url)
            hoverEvent = HoverEvent(HoverEvent.Action.SHOW_TEXT, Text("クリックでコピー"))
        }
        sender.spigot().sendMessage(line)
    }

    fun complete(sender: CommandSender, args: Array<out String>): List<String> {
        if (!sender.hasPermission(PERMISSION)) return emptyList()
        if (args.size == 2) {
            return listOf("send", "mode").filter { it.startsWith(args[1], ignoreCase = true) }
        }
        if (args.size == 3 && args[1].equals("mode", ignoreCase = true)) {
            return PackHostMode.entries.map { it.configValue }.filter { it.startsWith(args[2], ignoreCase = true) }
        }
        return emptyList()
    }
}
