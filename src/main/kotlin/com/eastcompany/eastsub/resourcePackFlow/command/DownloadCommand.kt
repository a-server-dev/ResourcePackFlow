package com.eastcompany.eastsub.resourcePackFlow.command

import com.eastcompany.eastsub.resourcePackFlow.ResourcePackFlow
import com.eastcompany.eastsub.resourcePackFlow.pack.LinkSource
import com.eastcompany.eastsub.resourcePackFlow.pack.PackHost
import net.md_5.bungee.api.chat.ClickEvent
import net.md_5.bungee.api.chat.HoverEvent
import net.md_5.bungee.api.chat.TextComponent
import net.md_5.bungee.api.chat.hover.content.Text
import org.bukkit.ChatColor
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import java.io.File
import java.net.URI

/** /resourcepack download : 本体と全アドオンのダウンロードリンクを候補として表示 */
class DownloadCommand(
    private val plugin: ResourcePackFlow
) {

    fun execute(sender: CommandSender) {
        if (sender !is Player) {
            sender.sendMessage("${ChatColor.RED}このコマンドはプレイヤーのみ実行できます。")
            return
        }

        val packFile = File(plugin.dataFolder, "pack.zip")
        if (!packFile.isFile || packFile.length() <= 0L) {
            sender.sendMessage("${ChatColor.RED}[ResourcePackFlow] リソースパックがまだビルドされていません。")
            return
        }

        val packHost = plugin.packHost

        // 適用時と同じく、LAN内の人にはLAN側のURLを渡す (PlugWiki から配れていないパックに使う)
        val root = if (plugin.packHttpServer.ensureRunning()) {
            plugin.configManager.selectPackUrl(sender)?.trimEnd('/')?.takeIf { isWebUrl(it) }
        } else {
            null
        }

        // PlugWiki から配っていれば、この人用の一時的な URL (3 回・30 分。出すたびに作り直す)。
        // 無ければ自分の Web サーバーの URL
        fun urlOf(fileName: String, file: File, selfPath: String): String? =
            packHost.hostedIfUnchanged(fileName, file)
                ?.let { packHost.playerUrl(fileName, it, sender.uniqueId, LinkSource.CHAT) }
                ?.takeIf { isWebUrl(it) }
                ?: root?.let { "$it/$selfPath" }

        // http(s) 以外のURLをクリック先に入れるとクライアントがメッセージを読めない
        val baseUrl = urlOf(PackHost.BASE_FILE, packFile, "pack.zip")
        if (baseUrl == null) {
            sender.sendMessage("${ChatColor.RED}[ResourcePackFlow] ダウンロード用URLを取得できませんでした。")
            return
        }

        sender.sendMessage("${ChatColor.GOLD}===== ダウンロードするパックを選択 =====")

        sendCandidate(
            player = sender,
            label = "${ChatColor.GREEN}[基本パック]",
            details = sizeText(packFile.length()),
            description = emptyList(),
            url = baseUrl
        )

        val manager = plugin.resourcePackManager.addonPacks
        val addons = manager.listAddons()

        for (addon in addons) {
            val url = urlOf(PackHost.addonFileName(addon.id), addon.file, "addons/${addon.id}.zip") ?: continue
            val info = plugin.addonSettingsManager.get(addon.id)

            val state = if (manager.isEnabled(sender.uniqueId, addon.id)) {
                "${ChatColor.GREEN}ON"
            } else {
                "${ChatColor.DARK_GRAY}OFF"
            }

            sendCandidate(
                player = sender,
                label = "${ChatColor.AQUA}[${colorize(info.name)}${ChatColor.AQUA}]",
                details = "${sizeText(addon.size)} $state",
                description = info.description.map { colorize(it) },
                url = url
            )
        }

        if (addons.isNotEmpty()) {
            sender.sendMessage("${ChatColor.GRAY}※手動で導入する場合は、基本パックを一番上に置いてください。")
        }
    }

    /** 1候補につき1行。行のどこを押してもダウンロードURLを開く */
    private fun sendCandidate(
        player: Player,
        label: String,
        details: String,
        description: List<String>,
        url: String
    ) {
        val hover = (description.map { "${ChatColor.GRAY}$it" } + "${ChatColor.YELLOW}クリックでダウンロード")
            .joinToString("\n")

        val line = TextComponent(*TextComponent.fromLegacyText("$label $details")).apply {
            clickEvent = ClickEvent(ClickEvent.Action.OPEN_URL, url)
            hoverEvent = HoverEvent(HoverEvent.Action.SHOW_TEXT, Text(TextComponent.fromLegacyText(hover)))
        }

        player.spigot().sendMessage(line)
    }

    private fun isWebUrl(url: String): Boolean {
        val scheme = runCatching { URI(url).scheme }.getOrNull()
        return scheme == "http" || scheme == "https"
    }

    private fun sizeText(bytes: Long) =
        "${ChatColor.GRAY}${String.format("%.1f MB", bytes / 1024.0 / 1024.0)}"

    private fun colorize(text: String) = ChatColor.translateAlternateColorCodes('&', text)
}
