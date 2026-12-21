package com.eastcompany.eastsub.resourcePackFlow.gui

import com.eastcompany.eastsub.resourcePackFlow.config.AutoApplyMode
import com.eastcompany.eastsub.resourcePackFlow.wiki.WikiText
import org.bukkit.Material

/**
 * /rpf setting の画面を、Wiki のインベントリの絵 (```inventory) にする。
 * 並びは [PlayerSettingsGui] と同じ位置・同じアイテムで、まだ一度も設定を変えていない人の画面を描く。
 * OP だけに出る「サーバー全体の設定」は描かない。
 */
object SettingsGuiWiki {

    const val MAIN_PART = "設定画面"
    const val MAIN_SUMMARY = "/rpf setting で開く設定画面"
    const val ADDONS_PART = "アドオン画面"
    const val ADDONS_SUMMARY = "/rpf setting の「アドオン」で開く、アドオンを選ぶ画面"

    /** アドオン 1 つ。icon は絵文字の名前 (bundle など) */
    data class Addon(val name: String, val icon: String, val on: Boolean)

    private const val ROW = PlayerSettingsGui.ROW

    fun mainPart(addons: List<Addon>): String {
        val slots = arrayOfNulls<String>(PlayerSettingsGui.MAIN_SIZE)
        val mode = AutoApplyMode.DEFAULT
        val toAddons = PlayerSettingsGui.ADDONS_TITLE
        val on = addons.count { it.on }

        slots[PlayerSettingsGui.AUTO_APPLY_SLOT] = slot(Material.OAK_DOOR, 1, "ログインした時")
        slots[PlayerSettingsGui.AUTO_APPLY_SLOT + ROW] =
            slot(PlayerSettingsGui.autoApplyMaterial(mode), 1, PlayerSettingsGui.AUTO_APPLY_LABELS[mode].orEmpty())
        slots[PlayerSettingsGui.ADDONS_SLOT] = slot(Material.CHEST, 2, "アドオン", toAddons)
        slots[PlayerSettingsGui.ADDONS_SLOT + ROW] =
            slot(PlayerSettingsGui.stateMaterial(on > 0), 2, "ON: $on / ${addons.size}", toAddons)
        slots[PlayerSettingsGui.DOWNLOAD_SLOT] = slot(Material.PAPER, 3, "ダウンロードURL")
        slots[PlayerSettingsGui.DOWNLOAD_SLOT + ROW] = slot(Material.MAP, 3, "パック ${addons.size + 1} 件")

        return block(PlayerSettingsGui.MAIN_TITLE, slots)
    }

    /** 1 ページ目を描く */
    fun addonsPart(addons: List<Addon>): String {
        val slots = arrayOfNulls<String>(PlayerSettingsGui.ADDONS_SIZE)
        val perPage = PlayerSettingsGui.ADDONS_PER_PAGE
        val pageCount = ((addons.size + perPage - 1) / perPage).coerceAtLeast(1)

        addons.take(perPage).forEachIndexed { index, addon ->
            val iconSlot = PlayerSettingsGui.ADDON_ICON_ROWS[index / ROW] + index % ROW
            slots[iconSlot] = slot(addon.icon, 1, addon.name)
            slots[iconSlot + ROW] = slot(PlayerSettingsGui.stateMaterial(addon.on), 2, if (addon.on) "ON" else "OFF")
        }

        if (addons.isEmpty()) {
            slots[PlayerSettingsGui.EMPTY_SLOT] = slot(Material.STRUCTURE_VOID, null, "利用できるアドオンはありません")
        }

        slots[PlayerSettingsGui.BACK_SLOT] = slot(Material.OAK_DOOR, 3, "設定に戻る", PlayerSettingsGui.MAIN_TITLE)
        slots[PlayerSettingsGui.GUIDE_SLOT] = slot(Material.BOOK, 4, "使い方 (1/$pageCount ページ)")
        if (pageCount > 1) {
            slots[PlayerSettingsGui.NEXT_SLOT] = slot(Material.ARROW, 4, "次のページ")
        }

        return block(PlayerSettingsGui.ADDONS_TITLE, slots)
    }

    /** アドオンのアイコンの設定 (マテリアル名 または item_model) から、絵文字の名前を決める */
    fun iconName(icon: String?): String =
        WikiText.itemEmoji(icon)?.trim(':') ?: Material.BUNDLE.key.key

    private fun slot(material: Material, number: Int?, label: String, goto: String? = null) =
        slot(material.key.key, number, label, goto)

    private fun slot(item: String, number: Int?, label: String, goto: String? = null): String = buildString {
        append(item)
        if (number != null) append('#').append(number)
        val text = label(label)
        if (text.isNotEmpty()) append('「').append(text).append('」')
        if (goto != null) append(" -> ").append(goto)
    }

    /** マスの表示名。色の記号と、絵の書き方の記号 (| 「」 " ->) を取り除く */
    fun label(text: String): String =
        WikiText.cell(WikiText.stripAmpersandColors(text))
            .replace(Regex("->|→|=>"), " ")
            .replace(Regex("[「」\"｜|]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun block(title: String, slots: Array<String?>): String = buildString {
        val rows = slots.size / ROW
        appendLine("```inventory チェスト ${rows}段 「$title」")
        for (r in 0 until rows) {
            appendLine((0 until ROW).joinToString(" | ") { slots[r * ROW + it].orEmpty() }.trimEnd().ifEmpty { "|" })
        }
        appendLine("```")
    }
}
