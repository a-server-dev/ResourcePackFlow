package com.eastcompany.eastsub.resourcePackFlow.pack

import com.eastcompany.eastsub.resourcePackFlow.ResourcePackFlow
import com.eastcompany.eastsub.resourcePackFlow.wiki.PlugWikiClient
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** config.yml の pack-host：リソースパックをどこから配るか */
enum class PackHostMode(val configValue: String, val label: String) {
    /** PlugWiki から配る（PlugWiki が無い・送れないときだけ、自分の Web サーバーで配る） */
    PLUGWIKI("plugwiki", "Wiki (PlugWiki) から配る"),

    /** いつも自分の Web サーバー (PackHttpServer) で配る (前の配り方) */
    SELF("self", "自分の Web サーバーで配る");

    companion object {
        val DEFAULT = PLUGWIKI

        /** 前の版の "auto" は plugwiki と同じ */
        fun fromConfig(value: String?): PackHostMode =
            entries.firstOrNull { it.configValue.equals(value?.trim(), ignoreCase = true) } ?: DEFAULT

        /** コマンドの引数から。分からなければ null */
        fun parse(value: String?): PackHostMode? =
            entries.firstOrNull { it.configValue.equals(value?.trim(), ignoreCase = true) }
    }
}

/** PlugWiki で配っているパックと、そのとき送ったファイルの更新日時・サイズ */
data class HostedPack(
    val download: PlugWikiClient.Download,
    val modified: Long,
    val size: Long
)

/** /rpf host で見せる、1 つのパックの今の配り方 */
data class PackHostStatus(
    val fileName: String,
    val label: String,
    val file: File,
    val sha1: String?,
    /** PlugWiki から配っていれば、その情報 */
    val hosted: PlugWikiClient.Download?,
    /** 自分で配っているときの理由 */
    val reason: String?
)

/**
 * 本体 pack.zip と追加パックを PlugWiki に渡して、PlugWiki から配ってもらう。
 *
 * - 送るのは自分専用のスレッドで行う（ファイルを写すので時間がかかる）
 * - PlugWiki に送れたパックだけ PlugWiki の URL を使い、送れていないパックは今までどおり PackHttpServer で配る。
 *   どちらかで必ず配れるので、プレイヤーがパックを受け取れなくなることはない
 * - PlugWiki での名前は「ResourcePackFlow/pack.zip」「ResourcePackFlow/<追加パックのID>.zip」
 */
class PackHost(
    private val plugin: ResourcePackFlow
) {

    companion object {
        const val BASE_FILE = "pack.zip"

        /** 1 つのパックを PlugWiki に送り終わるのを待つ時間 (中継モードではネットワーク越しになる) */
        private const val UPLOAD_TIMEOUT_MINUTES = 10L

        /** 送れなかったパックを、ふつうの同期では送り直さない時間（くり返し 25MB を送らないため） */
        private const val RETRY_AFTER_MILLIS = 5 * 60 * 1000L

        /** 追加パックの PlugWiki での名前（英数字と . _ - だけ。本体の pack.zip とはぶつけない） */
        fun addonFileName(id: String): String {
            val safe = id.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('.').ifBlank { "addon" }
            return if (safe.equals("pack", ignoreCase = true)) "addon-$safe.zip" else "$safe.zip"
        }
    }

    val mode: PackHostMode
        get() = PackHostMode.fromConfig(plugin.config.getString("pack-host"))

    /** 配り方を変えて config.yml に保存する。plugwiki にしたら、すぐ PlugWiki に送る */
    fun changeMode(next: PackHostMode) {
        plugin.config.set("pack-host", next.configValue)
        plugin.saveConfig()
        if (next == PackHostMode.SELF) {
            plugin.logger.info("[配信] 配り方を「${next.label}」にしました。")
        } else {
            loggedReason = null
            plugin.logger.info("[配信] 配り方を「${next.label}」にしました。PlugWiki に送ります。")
            syncSoon(force = true)
        }
    }

    private val hosted = ConcurrentHashMap<String, HostedPack>()
    private val errors = ConcurrentHashMap<String, String>()
    private val failedAt = ConcurrentHashMap<String, Long>()

    /** 起動してから、PlugWiki に同じものがあるかを確かめたパック */
    private val checkedRemote = ConcurrentHashMap.newKeySet<String>()

    private val pending = AtomicBoolean(false)
    private val pendingForce = AtomicBoolean(false)

    @Volatile
    private var uploading: String? = null

    /** PlugWiki で配れない理由（配れるなら null。まだ確かめていなければ null） */
    @Volatile
    var unavailableReason: String? = null
        private set

    @Volatile
    private var loggedReason: String? = null

    private val executor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ResourcePackFlow-PackHost").apply { isDaemon = true }
    }

    /** 配るパック（PlugWiki での名前 → ファイルと表示名） */
    fun targets(): Map<String, Pair<File, String>> = buildMap {
        put(BASE_FILE, File(plugin.dataFolder, "pack.zip") to "本体")
        plugin.resourcePackManager.addonPacks.listAddons().forEach {
            put(addonFileName(it.id), it.file to it.id)
        }
    }

    /**
     * PlugWiki へ送るのを予約する（すぐ戻る）。手元と同じものを配っていれば送らない。
     * @param force 少し前に送れなかったパックも、待たずに送り直す（ビルドの後・起動時・コマンドから）
     */
    fun syncSoon(force: Boolean = false) {
        if (mode == PackHostMode.SELF) return
        if (force) pendingForce.set(true)
        if (!pending.compareAndSet(false, true)) return

        try {
            executor.execute {
                pending.set(false)
                val f = pendingForce.getAndSet(false)
                try {
                    syncNow(f)
                } catch (e: Exception) {
                    plugin.logger.warning("[配信] PlugWiki への送信中にエラーが起きました: ${e.message}")
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            pending.set(false)
        }
    }

    private fun syncNow(force: Boolean) {
        if (mode == PackHostMode.SELF) return

        val wiki = plugin.wiki
        val reason = unavailableReasonOf(wiki)
        unavailableReason = reason
        if (reason != null || wiki == null) {
            hosted.clear()
            if (loggedReason != reason) {
                loggedReason = reason
                val message = "[配信] PlugWiki からは配れないので、自分の Web サーバーで配ります: $reason"
                plugin.logger.warning(message)
            }
            return
        }
        loggedReason = null

        val targets = targets()
        val addonPacks = plugin.resourcePackManager.addonPacks

        for ((name, entry) in targets) {
            val (file, label) = entry
            if (!file.isFile || file.length() <= 0L) continue

            val modified = file.lastModified()
            val size = file.length()
            val current = hosted[name]
            if (current != null && current.modified == modified && current.size == size) continue

            if (!force && System.currentTimeMillis() - (failedAt[name] ?: 0L) < RETRY_AFTER_MILLIS) continue

            try {
                val localSha = addonPacks.sha1Of(file)
                if (current?.download?.sha1 == localSha) {
                    hosted[name] = current.copy(modified = modified, size = size)
                    continue
                }

                // 起動して初めて見るパックは、PlugWiki がもう同じ中身を配っていれば送らない
                if (current == null && checkedRemote.add(name)) {
                    val remote = wiki.getDownload(name)
                    if (remote != null && remote.sha1.equals(localSha, ignoreCase = true)) {
                        setHosted(name, HostedPack(remote, modified, size))
                        clearError(name)
                        plugin.logger.info("[配信] $label ($name) は PlugWiki がもう同じものを配っているので、送りません: ${remote.url}")
                        continue
                    }
                }

                uploading = name
                plugin.logger.info("[配信] $label ($name, ${"%.1f".format(size / 1024.0 / 1024.0)} MB) を PlugWiki に送っています...")
                // PlugWikiClient が裏で送る。このスレッドは送り終わるまで待つ (次のパックを送るのは、その後)
                val download = try {
                    wiki.putDownload(name, file.toPath())?.get(UPLOAD_TIMEOUT_MINUTES, TimeUnit.MINUTES)
                } catch (e: ExecutionException) {
                    throw e.cause ?: e
                } ?: throw IllegalStateException(unavailableReasonOf(wiki) ?: "PlugWiki が見つかりません")

                setHosted(name, HostedPack(download, modified, size))
                clearError(name)
                plugin.logger.info("[配信] $label ($name) を PlugWiki から配ります: ${download.url}")
            } catch (e: Exception) {
                hosted.remove(name)
                val message = e.message ?: e.javaClass.simpleName
                errors[name] = message
                failedAt[name] = System.currentTimeMillis()
                plugin.logger.warning("[配信] $label ($name) を PlugWiki に送れませんでした。自分の Web サーバーで配ります: $message")
            } finally {
                uploading = null
            }
        }

        // addons から消えた追加パックは、PlugWiki でも配るのをやめる
        for (name in hosted.keys - targets.keys) {
            hosted.remove(name)
            runCatching { wiki.deleteDownload(name) }
                .onSuccess { plugin.logger.info("[配信] なくなった追加パック $name を PlugWiki で配るのをやめます。") }
                .onFailure { plugin.logger.warning("[配信] $name を PlugWiki から消せませんでした: ${it.message}") }
        }
    }

    /** 配っている版が変わったら、手で入れている人に知らせる */
    private fun setHosted(name: String, pack: HostedPack) {
        val previous = hosted.put(name, pack)
        if (previous == null || !previous.download.sha1.equals(pack.download.sha1, ignoreCase = true)) {
            plugin.packDownloads.packUpdated(name)
        }
    }

    /** PlugWiki が今配っている版 (pack-host が self なら null) */
    fun hostedDownload(fileName: String): PlugWikiClient.Download? {
        if (mode == PackHostMode.SELF) return null
        return hosted[fileName]?.download
    }

    /** PlugWiki での名前 → 表示名 (本体 / 追加パックの ID)。無ければ null */
    fun labelOf(fileName: String): String? = targets()[fileName]?.second

    /**
     * [download] を、[player] 用の一時的な URL (3 回・30 分) にする。出したことを記録する (落とされたときに、どこで出したかを見分けるため)。
     * PlugWiki が無い・古い・作れないときは null (自分の Web サーバーで配る)。
     */
    fun playerUrl(fileName: String, download: PlugWikiClient.Download, player: java.util.UUID, source: LinkSource): String? {
        val url = try {
            plugin.wiki?.downloadUrl(fileName, player)
        } catch (e: RuntimeException) {
            plugin.logger.warning("[配信] $fileName の URL を PlugWiki で作れませんでした。自分の Web サーバーで配ります: ${e.message}")
            null
        } ?: return null
        plugin.packDownloads.issued(player, fileName, source)
        return url
    }

    /** PlugWiki で配れない理由。配れるなら null */
    fun unavailableReasonOf(wiki: PlugWikiClient?): String? = when {
        wiki == null -> "PlugWiki 連携がまだ始まっていません"
        !wiki.isAvailable -> "PlugWiki が入っていません"
        !wiki.isDownloadAvailable -> "PlugWiki が古く、zip を配れません (1.2.3 以上が必要です)"
        else -> null
    }

    private fun clearError(name: String) {
        errors.remove(name)
        failedAt.remove(name)
    }

    /**
     * PlugWiki から配っている、この中身 (SHA-1) のパック。配っていない・中身が違う・pack-host が self なら null。
     * null のときは自分の Web サーバーの URL を使う。
     */
    fun hostedFor(fileName: String, sha1: String): PlugWikiClient.Download? {
        if (mode == PackHostMode.SELF) return null
        return hosted[fileName]?.download?.takeIf { it.sha1.equals(sha1, ignoreCase = true) }
    }

    /** SHA-1 を計算せずに確かめる版（ファイルの更新日時とサイズが、送ったときと同じなら同じ中身とみなす） */
    fun hostedIfUnchanged(fileName: String, file: File): PlugWikiClient.Download? {
        if (mode == PackHostMode.SELF) return null
        val h = hosted[fileName] ?: return null
        return h.download.takeIf { file.lastModified() == h.modified && file.length() == h.size }
    }

    /** /rpf host 用。SHA-1 を計算するので、メインスレッドでは呼ばない */
    fun status(): List<PackHostStatus> {
        val addonPacks = plugin.resourcePackManager.addonPacks
        return targets().map { (name, entry) ->
            val (file, label) = entry
            val sha1 = if (file.isFile && file.length() > 0L) runCatching { addonPacks.sha1Of(file) }.getOrNull() else null
            val download = sha1?.let { hostedFor(name, it) }
            val reason = when {
                download != null -> null
                sha1 == null -> "ファイルがありません"
                mode == PackHostMode.SELF -> "pack-host が self"
                unavailableReason != null -> unavailableReason
                uploading == name -> "PlugWiki に送っている途中"
                errors[name] != null -> "PlugWiki に送れませんでした: ${errors[name]}"
                hosted[name] != null -> "中身が変わったので、PlugWiki に送り直すところ"
                else -> "まだ PlugWiki に送っていません"
            }
            PackHostStatus(name, label, file, sha1, download, reason)
        }
    }

    fun shutdown() {
        executor.shutdownNow()
    }
}
