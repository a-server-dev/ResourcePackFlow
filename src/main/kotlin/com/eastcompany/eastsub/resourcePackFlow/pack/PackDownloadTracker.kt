package com.eastcompany.eastsub.resourcePackFlow.pack

import com.eastcompany.eastsub.resourcePackFlow.ResourcePackFlow
import com.eastcompany.eastsub.resourcePackFlow.config.AutoApplyMode
import com.eastcompany.eastsub.resourcePackFlow.config.ResourcePackMode
import com.eastcompany.eastsub.resourcePackFlow.wiki.PlugWikiClient
import net.md_5.bungee.api.chat.ClickEvent
import net.md_5.bungee.api.chat.HoverEvent
import net.md_5.bungee.api.chat.TextComponent
import net.md_5.bungee.api.chat.hover.content.Text
import org.bukkit.ChatColor
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Player
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** PlugWiki のプレイヤー用 URL を、どこで出したか */
enum class LinkSource(val configValue: String) {
    /** ゲーム内でリソースパックとして送った (マイクラが自動で受け取る) */
    GAME("game"),

    /** チャットにリンクを出した (ブラウザーで落として、手で入れる) */
    CHAT("chat");

    companion object {
        fun fromConfig(value: String?): LinkSource = entries.firstOrNull { it.configValue == value } ?: CHAT
    }
}

/**
 * PlugWiki のプレイヤー用 URL で落とされた記録を覚え、手で入れている人に、パックが更新されたことを教える。
 *
 * - 記録は「このプレイヤーは、このファイルのこの SHA-1 の版を、どこで出したリンクから落とした」(downloads.yml)
 * - 手で入れたパックの中身はサーバーからは見えないので、「持っている版」はこの記録だけで判断する
 *   (落としたけど入れていない人にも知らせが行くことはある)
 * - 知らせるのは、チャットのリンクから落とした人だけ。1 つの版につき 1 回だけ知らせる
 */
class PackDownloadTracker(
    private val plugin: ResourcePackFlow
) {

    companion object {
        /** ゲーム内で送ったパックは、マイクラがすぐに落とす。この時間内の知らせは、ゲーム内で送った分とみなす */
        private const val GAME_WINDOW_MILLIS = 5 * 60 * 1000L

        /** チャットのリンクは 30 分使える */
        private const val CHAT_WINDOW_MILLIS = 31 * 60 * 1000L
    }

    private data class Record(
        val sha1: String,
        val source: LinkSource,
        val at: Long,
        /** 更新を知らせた版 (同じ版で何度も知らせないため) */
        val notified: String?
    )

    private val file = File(plugin.dataFolder, "downloads.yml")

    /** プレイヤー → ファイル名 → 記録 */
    private val records = ConcurrentHashMap<UUID, ConcurrentHashMap<String, Record>>()

    /** 一度も落としていない人に、ダウンロードの手順をすすめた本体の版 (同じ版で何度もすすめないため) */
    private val recommended = ConcurrentHashMap<UUID, String>()

    /** (プレイヤー, ファイル名) → 最後にその場所で URL を出した時刻 */
    private val issuedGame = ConcurrentHashMap<Pair<UUID, String>, Long>()
    private val issuedChat = ConcurrentHashMap<Pair<UUID, String>, Long>()

    private val saveLock = Any()

    /** downloads.yml を読み、PlugWiki からの知らせを受け取り始める */
    fun start(wiki: PlugWikiClient?) {
        load()
        val listening = runCatching { wiki?.onDownloaded(::onDownloaded) == true }
            .onFailure { plugin.logger.warning("[配信] PlugWiki のダウンロードの知らせを受け取れません: ${it.message}") }
            .getOrDefault(false)
        if (listening) {
            plugin.logger.info("[配信] PlugWiki のダウンロードの知らせを受け取ります (記録 ${records.values.sumOf { it.size }} 件)。")
        }
    }

    /** PlugWiki のプレイヤー用 URL を出した */
    fun issued(player: UUID, fileName: String, source: LinkSource) {
        val map = if (source == LinkSource.GAME) issuedGame else issuedChat
        map[player to fileName] = System.currentTimeMillis()
    }

    /** PlugWiki のスレッドから呼ばれる。同じ知らせが 2 回届いても、同じ記録になるだけ */
    private fun onDownloaded(e: PlugWikiClient.DownloadUsed) {
        if (!e.completed) return

        val now = System.currentTimeMillis()
        val source = sourceOf(e.player, e.file, now)
        val perPlayer = records.computeIfAbsent(e.player) { ConcurrentHashMap() }
        val previous = perPlayer[e.file]
        perPlayer[e.file] = Record(
            sha1 = e.sha1,
            source = source,
            at = e.at?.toEpochMilli() ?: now,
            // 同じ版をまた落としただけなら、知らせた記録は残す
            notified = previous?.notified?.takeIf { previous.sha1.equals(e.sha1, ignoreCase = true) }
        )
        save()

        val name = plugin.server.getOfflinePlayer(e.player).name ?: e.player.toString()
        plugin.logger.info("[配信] $name が ${e.file} (SHA-1: ${e.sha1.take(12)}) を落としました (${if (source == LinkSource.GAME) "ゲーム内" else "チャットのリンク"})。")
    }

    /**
     * 知らせの URL をどこで出したか。知らせには URL の種類が入っていないので、出した時刻から決める。
     * ゲーム内で送ったパックはマイクラがすぐ落とすので、少し前にゲーム内で送っていれば、ゲーム内の分とみなす。
     * 分からないとき (起動し直した直後など) はチャットのリンクとみなす (知らせが余分に行くだけで、漏れない)。
     */
    private fun sourceOf(player: UUID, fileName: String, now: Long): LinkSource {
        val key = player to fileName
        val game = issuedGame[key]?.takeIf { now - it < GAME_WINDOW_MILLIS }
        val chat = issuedChat[key]?.takeIf { now - it < CHAT_WINDOW_MILLIS }
        return when {
            game != null && (chat == null || chat <= game) -> LinkSource.GAME
            chat != null -> LinkSource.CHAT
            game != null -> LinkSource.GAME
            else -> LinkSource.CHAT
        }
    }

    /** PlugWiki で配るパックの版が変わった (どのスレッドからでもよい)。オンラインの人に知らせる */
    fun packUpdated(fileName: String) {
        plugin.server.scheduler.runTask(plugin, Runnable {
            for (player in plugin.server.onlinePlayers) {
                if (fileName == PackHost.BASE_FILE) recommendIfNeverDownloaded(player)
                notifyIfOutdated(player, fileName)
            }
        })
    }

    /** 入ってきた人に、手で入れているパックが古くなっていれば知らせる (メインスレッドで呼ぶ) */
    fun onJoin(player: Player) {
        recommendIfNeverDownloaded(player)
        val files = records[player.uniqueId]?.keys?.toList() ?: return
        files.forEach { notifyIfOutdated(player, it) }
    }

    /**
     * 本体のパックを一度も PlugWiki から落としていない人 (ゲーム内でもチャットのリンクでも) に、入れ方をすすめる。
     * ログインしたときに自動で受け取る人には出さない。本体の版ごとに 1 回だけ。
     * PlugWiki から配っていないとき (落とした記録が取れない) は出さない。
     */
    private fun recommendIfNeverDownloaded(player: Player) {
        if (!player.isOnline) return
        if (autoAppliesOnLogin(player)) return
        if (records[player.uniqueId]?.containsKey(PackHost.BASE_FILE) == true) return

        val current = plugin.packHost.hostedDownload(PackHost.BASE_FILE) ?: return
        if (current.sha1.equals(recommended[player.uniqueId], ignoreCase = true)) return

        player.sendMessage("${ChatColor.YELLOW}[リソースパック] このサーバーのリソースパックを、まだダウンロードしていないようです。")
        player.sendMessage("${ChatColor.GRAY}手で入れる手順:")
        player.sendMessage("${ChatColor.GRAY} 1. 下の [ダウンロード] を押し、出てきたリンクから zip を落とす")
        player.sendMessage("${ChatColor.GRAY} 2. マイクラの「設定 → リソースパック → パックフォルダーを開く」に、zip をそのまま入れる")
        player.sendMessage("${ChatColor.GRAY} 3. リソースパックの画面で有効にする (基本パックを一番上に)")
        player.sendMessage("${ChatColor.GRAY}ゲームの中でそのまま受け取るなら [今すぐ読み込む] を押してください。")

        player.spigot().sendMessage(
            button("[ダウンロード]", ChatColor.YELLOW, "/resourcepack download", "基本パックとアドオンのリンクを出す"),
            TextComponent("   "),
            button("[今すぐ読み込む]", ChatColor.GREEN, "/resourcepack apply", "ゲームの中でリソースパックを受け取る"),
            TextComponent("   "),
            button("[ログインした時の設定]", ChatColor.AQUA, "/resourcepack setting", "次から自動で受け取るようにもできます")
        )

        recommended[player.uniqueId] = current.sha1
        save()
    }

    private fun button(label: String, color: ChatColor, command: String, hover: String): TextComponent =
        TextComponent(*TextComponent.fromLegacyText("$color${ChatColor.BOLD}$label")).apply {
            clickEvent = ClickEvent(ClickEvent.Action.RUN_COMMAND, command)
            hoverEvent = HoverEvent(HoverEvent.Action.SHOW_TEXT, Text(hover))
        }

    private fun notifyIfOutdated(player: Player, fileName: String) {
        if (!player.isOnline) return
        val record = records[player.uniqueId]?.get(fileName) ?: return
        if (record.source != LinkSource.CHAT) return
        // ログインしたときに自動で受け取る人は、手で入れ直さなくても新しい版が届くので知らせない
        if (autoAppliesOnLogin(player)) return

        val host = plugin.packHost
        val current = host.hostedDownload(fileName) ?: return
        if (current.sha1.equals(record.sha1, ignoreCase = true)) return
        if (current.sha1.equals(record.notified, ignoreCase = true)) return

        val url = host.playerUrl(fileName, current, player.uniqueId, LinkSource.CHAT) ?: return
        val label = host.labelOf(fileName) ?: fileName
        val title = if (label == "本体") "基本パック" else "アドオン「${plugin.addonSettingsManager.get(label).name}${ChatColor.YELLOW}」"

        player.sendMessage(
            ChatColor.translateAlternateColorCodes(
                '&',
                "${ChatColor.YELLOW}[リソースパック] 手で入れている${title}が更新されました。新しい版をダウンロードして、入れ直してください。"
            )
        )
        val line = TextComponent(*TextComponent.fromLegacyText("${ChatColor.AQUA}${ChatColor.UNDERLINE}[新しい版をダウンロード]")).apply {
            clickEvent = ClickEvent(ClickEvent.Action.OPEN_URL, url)
            hoverEvent = HoverEvent(HoverEvent.Action.SHOW_TEXT, Text("クリックでダウンロード (30 分の間、3 回まで使えます)"))
        }
        player.spigot().sendMessage(line)

        records[player.uniqueId]?.computeIfPresent(fileName) { _, r -> r.copy(notified = current.sha1) }
        save()
    }

    /** ログインしたときにパックを自動で送る人か (サーバーの設定が force、または off で本人の設定が「自動で適用」) */
    private fun autoAppliesOnLogin(player: Player): Boolean =
        when (plugin.configManager.resourcePackMode) {
            ResourcePackMode.FORCE -> true
            ResourcePackMode.MESSAGE -> false
            ResourcePackMode.OFF -> plugin.playerSettingsManager.getAutoApply(player.uniqueId) == AutoApplyMode.APPLY
        }

    private fun load() {
        if (!file.isFile) return
        val yaml = YamlConfiguration()
        yaml.options().pathSeparator('/')
        runCatching { yaml.load(file) }.onFailure {
            plugin.logger.warning("[配信] downloads.yml を読めませんでした: ${it.message}")
            return
        }
        yaml.getConfigurationSection("recommended")?.let { section ->
            for (id in section.getKeys(false)) {
                val uuid = runCatching { UUID.fromString(id) }.getOrNull() ?: continue
                section.getString(id)?.let { recommended[uuid] = it }
            }
        }

        val players = yaml.getConfigurationSection("players") ?: return
        for (id in players.getKeys(false)) {
            val uuid = runCatching { UUID.fromString(id) }.getOrNull() ?: continue
            val section = players.getConfigurationSection(id) ?: continue
            val map = ConcurrentHashMap<String, Record>()
            for (fileName in section.getKeys(false)) {
                val s = section.getConfigurationSection(fileName) ?: continue
                val sha1 = s.getString("sha1") ?: continue
                map[fileName] = Record(sha1, LinkSource.fromConfig(s.getString("source")), s.getLong("at"), s.getString("notified"))
            }
            if (map.isNotEmpty()) records[uuid] = map
        }
    }

    private fun save() {
        synchronized(saveLock) {
            val yaml = YamlConfiguration()
            yaml.options().pathSeparator('/')
            yaml.options().setHeader(
                listOf(
                    "PlugWiki のプレイヤー用 URL で落とされたパックの記録 (ResourcePackFlow が書く)",
                    "source: game = ゲーム内で受け取った / chat = チャットのリンクから落とした (手で入れている)"
                )
            )
            for ((uuid, map) in records) {
                for ((fileName, r) in map) {
                    val base = "players/$uuid/$fileName"
                    yaml.set("$base/sha1", r.sha1)
                    yaml.set("$base/source", r.source.configValue)
                    yaml.set("$base/at", r.at)
                    yaml.set("$base/notified", r.notified)
                }
            }
            for ((uuid, sha1) in recommended) {
                yaml.set("recommended/$uuid", sha1)
            }
            runCatching { yaml.save(file) }
                .onFailure { plugin.logger.warning("[配信] downloads.yml に書けませんでした: ${it.message}") }
        }
    }
}
