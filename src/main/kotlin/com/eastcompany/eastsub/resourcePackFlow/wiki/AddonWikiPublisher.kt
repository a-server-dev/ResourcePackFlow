package com.eastcompany.eastsub.resourcePackFlow.wiki

import com.eastcompany.eastsub.resourcePackFlow.ResourcePackFlow
import com.eastcompany.eastsub.resourcePackFlow.config.AddonInfo
import com.eastcompany.eastsub.resourcePackFlow.gui.SettingsGuiWiki
import com.eastcompany.eastsub.resourcePackFlow.pack.AddonPack
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * PlugWiki に「アドオン一覧」のページと、/rpf setting の画面の絵 (部品) を送る。
 *
 * - 起動時と /rpf reload のとき
 * - /rpf addon で名前などを変えたとき (続けて変えることが多いので [DELAY_TICKS] 待ってまとめる)
 * - addons フォルダの zip を入れ替えても気づけるよう、[CHECK_TICKS] ごとに見直す
 *
 * 前回送った内容と同じなら送らない。[changed] はどのスレッドから呼んでもよい。送るのはメインスレッド。
 */
class AddonWikiPublisher(
    private val plugin: ResourcePackFlow
) {

    private val scheduled = AtomicBoolean(false)

    @Volatile
    private var lastSent: String? = null

    /** アドオンの設定が変わった */
    fun changed() = schedule(DELAY_TICKS)

    /** すぐに (次の tick に) 送る */
    fun publishSoon() = schedule(1L)

    /** 起動時: すぐ送り、そのあと定期的に見直す */
    fun start() {
        publishSoon()
        try {
            plugin.server.scheduler.runTaskTimer(plugin, Runnable { flush() }, CHECK_TICKS, CHECK_TICKS)
        } catch (e: Exception) {
            plugin.logger.warning("[PlugWiki] アドオン一覧の見直しを予約できませんでした: $e")
        }
    }

    private fun schedule(delay: Long) {
        if (!scheduled.compareAndSet(false, true)) return
        try {
            plugin.server.scheduler.runTaskLater(plugin, Runnable { flush() }, delay)
        } catch (e: Exception) {
            scheduled.set(false)
            plugin.logger.warning("[PlugWiki] アドオン一覧の送信を予約できませんでした: $e")
        }
    }

    /** 今のアドオン一覧を送る (メインスレッド) */
    fun flush() {
        scheduled.set(false)
        val wiki = plugin.wikiData ?: return
        if (!wiki.isAvailable) return

        val sent = try {
            val addons = plugin.resourcePackManager.addonPacks.listAddons()
                .map { it to plugin.addonSettingsManager.get(it.id) }
            val gui = addons.map { (addon, info) ->
                SettingsGuiWiki.Addon(
                    info.name.ifBlank { addon.id },
                    SettingsGuiWiki.iconName(info.icon),
                    info.defaultEnabled
                )
            }
            Triple(page(addons), SettingsGuiWiki.mainPart(gui), SettingsGuiWiki.addonsPart(gui))
        } catch (e: Exception) {
            plugin.logger.warning("[PlugWiki] アドオン一覧のページを作れませんでした: ${e.message}")
            return
        }

        val key = sent.toList().joinToString("\u0000")
        if (key == lastSent) return
        val (body, mainPart, addonsPart) = sent
        wiki.putPage(PAGE, body)
        wiki.putPart(SettingsGuiWiki.MAIN_PART, SettingsGuiWiki.MAIN_SUMMARY, mainPart)
        wiki.putPart(SettingsGuiWiki.ADDONS_PART, SettingsGuiWiki.ADDONS_SUMMARY, addonsPart)
        lastSent = key
    }

    companion object {
        const val PAGE = "アドオン一覧"

        /** 変更からまとめて送るまで (30 秒) */
        const val DELAY_TICKS = 20L * 30

        /** zip の入れ替えに気づくための見直し間隔 (5 分) */
        const val CHECK_TICKS = 20L * 60 * 5

        fun page(addons: List<Pair<AddonPack, AddonInfo>>): String = buildString {
            appendLine("# アドオン一覧")
            appendLine()
            appendLine("アドオンは、基本のリソースパックとは別に配られる追加パックです。")
            appendLine("`/rpf setting` の「アドオン」から、使うものだけ ON にできます。ON / OFF は、次にリソースパックを読み込んだときから使われます。")
            appendLine()

            if (addons.isEmpty()) {
                appendLine("今はアドオンがありません。")
            } else {
                appendLine("| アドオン | 最初の状態 | 大きさ | 説明 |")
                appendLine("|:--|:--:|--:|:--|")
                for ((addon, info) in addons) {
                    val icon = WikiText.itemEmoji(info.icon)?.let { "$it " }.orEmpty()
                    val name = WikiText.cell(WikiText.stripAmpersandColors(info.name)).ifEmpty { addon.id }
                    val state = if (info.defaultEnabled) "ON" else "OFF"
                    val desc = WikiText.cell(WikiText.stripAmpersandColors(info.description.joinToString("\n")))
                    appendLine("| $icon$name | $state | ${sizeText(addon.size)} | $desc |")
                }
                appendLine()
                appendLine("「最初の状態」は、自分で一度も切り替えていないときの状態です。")
                appendLine("重いアドオンを OFF にすると、リソースパックの読み込みが速くなります。")
            }

            appendLine()
            appendLine("[[リソースパックの設定>{{root}}/リソースパックの設定]] / [[{{root}} のトップ>{{root}}]]")
        }

        fun sizeText(bytes: Long): String = when {
            bytes >= 1024L * 1024 -> String.format(Locale.ROOT, "%.1f MB", bytes / 1024.0 / 1024.0)
            else -> String.format(Locale.ROOT, "%.0f KB", maxOf(1.0, bytes / 1024.0))
        }
    }
}
