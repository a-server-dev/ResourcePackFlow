package com.eastcompany.eastsub.resourcePackFlow.listener

import com.eastcompany.eastsub.resourcePackFlow.ResourcePackFlow
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerResourcePackStatusEvent
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * パックを送ったことと、クライアントの返事 (PlayerResourcePackStatusEvent) をログに出す。
 * 返事が来ないまま時間がたったら、それもログに出す (Velocity などの途中で止まっていないかを見るため)。
 */
class PackStatusLogger(
    private val plugin: ResourcePackFlow
) : Listener {

    private data class Sent(
        val label: String,
        val sha1: String?,
        val at: Long,
        var lastStatus: String? = null
    )

    /** プレイヤー → パックの UUID → 送った記録 */
    private val sent = ConcurrentHashMap<UUID, ConcurrentHashMap<UUID, Sent>>()

    /** 直し方を教えた時刻 (同じ送信で何度も出さないため) */
    private val toldAt = ConcurrentHashMap<UUID, Long>()

    /** パックを送った直後に呼ぶ (メインスレッド) */
    fun sent(player: Player, packId: UUID, label: String, url: String, sha1: String?) {
        val record = Sent(label, sha1, System.currentTimeMillis())
        sent.computeIfAbsent(player.uniqueId) { ConcurrentHashMap() }[packId] = record

        plugin.logger.info(
            "[送信] ${player.name} へ $label を送りました: Player#addResourcePack(id=$packId, sha1=${sha1 ?: "なし"}, prompt=なし, force=false) URL: $url"
        )

        // 返事が来なければ知らせる
        plugin.server.scheduler.runTaskLater(plugin, Runnable {
            val current = sent[player.uniqueId]?.get(packId)
            if (current !== record || current.lastStatus != null) return@Runnable
            if (!player.isOnline) return@Runnable
            plugin.logger.warning(
                "[状態] ${player.name} の $label に、${WAIT_SECONDS} 秒たってもクライアントから返事がありません " +
                        "(id=$packId)。クライアントに届いていないか、確認の画面で止まっている疑いがあります。"
            )
        }, WAIT_SECONDS * 20L)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onStatus(event: PlayerResourcePackStatusEvent) {
        val player = event.player
        val record = sent[player.uniqueId]?.get(event.id)
        val status = event.status.name

        if (record == null) {
            plugin.logger.info("[状態] ${player.name}: このプラグインが送っていないパック (id=${event.id}) → $status")
            return
        }

        val elapsed = System.currentTimeMillis() - record.at
        val previous = record.lastStatus
        record.lastStatus = status

        val hint = when (event.status) {
            PlayerResourcePackStatusEvent.Status.DOWNLOADED ->
                if (previous == "ACCEPTED" && elapsed < 300) " (すぐ済んだので、手元にある同じ SHA-1 のパックを使ったか、Velocity が「もう入っている」と答えた疑い)" else ""
            PlayerResourcePackStatusEvent.Status.DECLINED ->
                if (elapsed < QUICK_DECLINE_MS) " (すぐ断られた。クライアントのサーバー一覧で、このサーバーの「サーバーリソースパック」が「無効」になっている)"
                else " (確認の画面で「いいえ」を押された)"
            PlayerResourcePackStatusEvent.Status.FAILED_DOWNLOAD -> " (ダウンロードに失敗。URL に届かないか、SHA-1 が合わない)"
            PlayerResourcePackStatusEvent.Status.INVALID_URL -> " (URL がおかしいと言われた)"
            PlayerResourcePackStatusEvent.Status.FAILED_RELOAD -> " (読み込みに失敗。パックの中身が壊れている疑い)"
            PlayerResourcePackStatusEvent.Status.DISCARDED -> " (新しいものに置き換えられた・外された)"
            else -> ""
        }

        plugin.logger.info("[状態] ${player.name} の ${record.label} → $status (送ってから ${elapsed} ms)$hint")

        if (event.status == PlayerResourcePackStatusEvent.Status.DECLINED && elapsed < QUICK_DECLINE_MS) {
            tellHowToEnable(player)
        }
    }

    /** 確認の画面も出さずに断られたときは、マイクラの設定で止まっているので、直し方を本人に教える (1 回の送信で 1 回だけ) */
    private fun tellHowToEnable(player: Player) {
        val now = System.currentTimeMillis()
        val last = toldAt[player.uniqueId]
        if (last != null && now - last < 10_000L) return
        toldAt[player.uniqueId] = now

        player.sendMessage("§c[リソースパック] マイクラの設定で、このサーバーのリソースパックを受け取らないようになっています。")
        player.sendMessage("§7受け取るには: タイトル画面の「マルチプレイ」→ このサーバーを選んで「編集」→")
        player.sendMessage("§7「サーバーリソースパック」を「有効」か「確認」にして「完了」→ 入り直して §f/rpf apply")
        player.sendMessage("§7(前に確認の画面で「いいえ」を押すと、この設定が「無効」になります)")
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onQuit(event: PlayerQuitEvent) {
        sent.remove(event.player.uniqueId)
        toldAt.remove(event.player.uniqueId)
    }

    companion object {
        const val WAIT_SECONDS = 30L

        /** これより早く断られたら、確認の画面は出ていない (クライアントの設定で断っている) */
        const val QUICK_DECLINE_MS = 1_500L
    }
}
