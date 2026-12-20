package com.eastcompany.eastsub.resourcePackFlow.wiki; // ← コピーしたら、自分のプラグインのパッケージに書き換える

import org.bukkit.Bukkit;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.RegisteredServiceProvider;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.logging.Level;

/**
 * PlugWiki に自分のプラグインのページを送るための 1 ファイル。プラグインのソースにそのままコピーして使う。
 *
 * <ul>
 *   <li>同じサーバーの PlugWiki に渡すだけなので、API キーも Wiki の URL も要らない。
 *       PlugWiki が中継モードなら、PlugWiki がメインの Wiki へ送ってくれる</li>
 *   <li>PlugWiki のクラスを直接参照しないので、plugin.yml / paper-plugin.yml のどちらのプラグインでも動き、
 *       PlugWiki が入っていないサーバーでもエラーにならない（何もしない）</li>
 *   <li>書き込みは自分専用のスレッドで順番に行うので、メインスレッドから呼んでよい</li>
 *   <li>ページ名は root（例: "ResourcePackFlow"）からの相対名。"" は root のページそのもの</li>
 *   <li>本文の {{root}} は root に置き換わる（例: [[操作方法>{{root}}/操作方法]]）</li>
 * </ul>
 *
 * <pre>
 * // onEnable
 * wiki = new PlugWikiClient(this, getConfig().getString("wiki-root", "ResourcePackFlow"));
 * wiki.publishResources();                       // jar の wiki/ フォルダのページと画像を送る（起動直後に 1 回）
 *
 * // データが変わったとき（ショップの中身を変えた、座標を変えた など）
 * wiki.putPage("ショップ", buildShopMarkdown());
 *
 * // onDisable
 * wiki.close();
 * </pre>
 *
 * zip（リソースパックなど）を PlugWiki に配ってもらうこともできる（PlugWiki 1.2.3 から）。
 * <pre>
 * wiki.putDownload("pack.zip", packFile).thenAccept(d -&gt; {
 *     if (d == null) return;                     // PlugWiki が無い → 自分で配る
 *     packHash = HexFormat.of().parseHex(d.sha1());
 * }).exceptionally(e -&gt; { ... 自分で配る ... ; return null; });
 *
 * // プレイヤーに送るたびに、その人用の一時的な URL を作る（3 回・30 分まで。PlugWiki 1.2.3 から）
 * String url = wiki.downloadUrl("pack.zip", player.getUniqueId());
 * if (url != null) player.setResourcePack(url, packHash);
 *
 * // その URL で落とされたら知らせてもらう（チャットのリンクからブラウザーで落とした人も分かる）
 * wiki.onDownloaded(e -&gt; {
 *     if (e.completed()) rememberVersion(e.player(), e.file(), e.sha1()); // 古い版を持っている人に、更新を教えるため
 * });
 * </pre>
 *
 * PlugWiki: https://github.com/a-server-dev/PlugWiki
 */
public final class PlugWikiClient implements AutoCloseable {

    /** このファイルの版。PlugWiki の /download/PlugWikiClient.java と比べて古ければ取り直す */
    public static final String VERSION = "7";

    private static final String API = "com.eastcompany.eastsub.plugWiki.api.PlugWikiApi";
    private static final String RESOURCE_DIR = "wiki/";
    /** jar の wiki/commands/ は、Wiki の commands/root/ に置く（コマンド一覧に載る） */
    private static final String COMMANDS_DIR = "commands/";
    /** jar の wiki/_parts/ は部品（Web では編集できない。いつもプラグインの内容で置き換える） */
    private static final String PARTS_DIR = "_parts/";
    /** 部品の先頭の概要（---（改行）summary: 概要（改行）---） */
    private static final java.util.regex.Pattern PART_SUMMARY =
            java.util.regex.Pattern.compile("\\A\\s*---[ \\t]*\\r?\\n(?:.*\\r?\\n)*?\\s*(?:summary|概要)\\s*[:：]\\s*\\S");
    private static final List<String> IMAGE_EXTENSIONS = List.of("png", "jpg", "jpeg", "gif", "webp");

    private final Plugin plugin;
    private final String root;
    private final ExecutorService worker;
    private volatile boolean warnedMissing;

    /**
     * @param plugin 自分のプラグイン
     * @param root   このプラグインのページを置く階層（例: "ResourcePackFlow"）。設定ファイルから読めるようにしておくとよい
     */
    public PlugWikiClient(Plugin plugin, String root) {
        this.plugin = plugin;
        this.root = trimSlashes(root);
        if (this.root.isEmpty()) throw new IllegalArgumentException("root を指定してください（例: プラグイン名）");
        this.worker = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, plugin.getName() + "-PlugWiki");
            t.setDaemon(true);
            return t;
        });
    }

    /** 同じサーバーに PlugWiki があり、使えるか */
    public boolean isAvailable() {
        return provider() != null;
    }

    public String root() {
        return root;
    }

    /** root からの相対名を、Wiki のページ名にする（"" → root、"ショップ" → root/ショップ） */
    public String fullName(String name) {
        String n = trimSlashes(name);
        return n.isEmpty() ? root : root + "/" + n;
    }

    /** コマンドのページ名にする（"shop" → commands/root/shop、"shop/sell" → commands/root/shop/sell） */
    public String commandName(String command) {
        String n = trimSlashes(command);
        if (n.isEmpty()) throw new IllegalArgumentException("コマンド名を指定してください（例: \"shop\"）");
        return "commands/" + root + "/" + n;
    }

    // ---- 書き込み（裏で順番に送る。すぐ戻る） ----

    /** ページを作る、または丸ごと置き換える。中身が前回と同じなら PlugWiki は書き込まない */
    public void putPage(String name, String markdown) {
        String path = fullName(name);
        String text = markdown.replace("{{root}}", root);
        submit(() -> invoke("putPage", new Class<?>[]{String.class, String.class}, path, text));
    }

    /**
     * コマンドの説明ページを作る、または丸ごと置き換える（commands/root/コマンド）。
     * 1 つのコマンド（/shop と /shop ~ のサブコマンド全部）を 1 ページにまとめる。Wiki の「コマンド一覧」に、
     * タイトルと、タイトルのすぐ下の 1 段落目（短い説明）が載る。長くなるなら "shop/sell" のように下に分けてよい（一覧には出ない）。
     * 同梱するなら jar の wiki/commands/shop.md に置けば、publishResources() が送る（人の編集を優先する）
     */
    public void putCommandPage(String command, String markdown) {
        String path = commandName(command);
        String text = markdown.replace("{{root}}", root);
        submit(() -> invoke("putPage", new Class<?>[]{String.class, String.class}, path, text));
    }

    /**
     * 部品を作る、または丸ごと置き換える（root/_parts/名前）。部品は Web では編集できず、いつもプラグインの内容になる。
     * 人が書くページに #part(名前) と書くと、そこに入る（表・インベントリの絵・画像など、プラグインが最新に保ちたい部分に使う）。
     * プラグインのバージョンでしか変わらない部品は、jar の wiki/_parts/名前.md に置けば publishResources() が送る
     *
     * @param summary 概要（必須）。Wiki の編集画面で部品を選ぶときに出る一言（例: "カーディーラーの品揃えと値段"）
     */
    public void putPart(String name, String summary, String markdown) {
        String n = trimSlashes(name);
        if (n.isEmpty()) throw new IllegalArgumentException("部品の名前を指定してください（例: \"在庫\"）");
        String s = summary == null ? "" : summary.replace('\r', ' ').replace('\n', ' ').trim();
        if (s.isEmpty()) throw new IllegalArgumentException("部品の概要を指定してください（例: \"カーディーラーの品揃えと値段\"）");
        putPage(PARTS_DIR + n, "---\nsummary: " + s + "\n---\n" + markdown);
    }

    public void deletePart(String name) {
        deletePage(PARTS_DIR + trimSlashes(name));
    }

    public void deleteCommandPage(String command) {
        String path = commandName(command);
        submit(() -> invoke("deletePage", new Class<?>[]{String.class}, path));
    }

    public void deletePage(String name) {
        String path = fullName(name);
        submit(() -> invoke("deletePage", new Class<?>[]{String.class}, path));
    }

    /** 画像を送る（png / jpg / gif / webp）。ページには ![説明](/files/{{root}}/ファイル名) と書く */
    public void putFile(String name, byte[] data) {
        String path = fullName(name);
        byte[] copy = data.clone();
        submit(() -> invoke("putFile", new Class<?>[]{String.class, byte[].class}, path, copy));
    }

    /**
     * jar の中の wiki/ フォルダにあるページ（.md）と画像を、まとめて送る。
     * Wiki で人が編集したページは上書きされない（人の編集を .md に取り込み、「取り込み済み」の印を書くと、また更新されるようになる）。
     * 他のプラグインの読み込みが終わってから送るよう、サーバーの最初のティックまで待つ。
     * <ul>
     *   <li>wiki/index.md → root のページ</li>
     *   <li>wiki/コマンド.md → root/コマンド</li>
     *   <li>wiki/更新履歴.md → root/更新履歴</li>
     *   <li>wiki/commands/shop.md → commands/root/shop（コマンド一覧に載る。/shop ~ を全部まとめたページ）</li>
     *   <li>wiki/_parts/設定画面.md → 部品 root/_parts/設定画面（ページに #part(root/設定画面) と書くと入る。いつもプラグインの内容で置き換える。
     *       先頭に ---（改行）summary: 概要（改行）--- を書く）</li>
     *   <li>wiki/images/ball.png → 画像 root/images/ball.png</li>
     * </ul>
     */
    public void publishResources() {
        Bukkit.getScheduler().runTask(plugin, () -> submit(this::publishResourcesNow));
    }

    // ---- 読み取り（その場で問い合わせる。中継モードではネットワーク越しなので、メインスレッドで呼ばない） ----

    /** 今の本文。無い・PlugWiki が無いときは null */
    public String getPage(String name) {
        Object r = invoke("getPage", new Class<?>[]{String.class}, fullName(name));
        return r instanceof String s ? s : null;
    }

    /** ページの URL（ゲーム内でクリックできるリンクを出すときに）。PlugWiki が無いときは null */
    public String pageUrl(String name) {
        Object r = invoke("pageUrl", new Class<?>[]{String.class}, fullName(name));
        return r instanceof String s ? s : null;
    }

    /** 画像の URL。PlugWiki が無いときは null */
    public String fileUrl(String name) {
        Object r = invoke("fileUrl", new Class<?>[]{String.class}, fullName(name));
        return r instanceof String s ? s : null;
    }

    // ---- zip の配布（PlugWiki 1.2.3 から） ----

    /**
     * PlugWiki が配っている zip。
     *
     * @param server    送ったサーバーの ID（PlugWiki の config.yml の server-id）
     * @param name      プラグイン名/ファイル名.zip
     * @param url       署名の無い URL（既定ではこの URL では落とせない。プレイヤーには downloadUrl を渡す）
     * @param sha1      SHA-1（16 進 40 文字）。リソースパックを送るときのハッシュに使う
     * @param size      バイト数
     * @param updatedAt 置いた日時
     */
    public record Download(String server, String name, String url, String sha1, long size, java.time.Instant updatedAt) {
    }

    /** PlugWiki があり、zip の配布に対応しているか（古い PlugWiki なら false） */
    public boolean isDownloadAvailable() {
        Object p = provider();
        if (p == null) return false;
        try {
            p.getClass().getMethod("putDownload", String.class, Path.class);
            return true;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    /**
     * zip を PlugWiki に渡して配ってもらう。同じ名前なら入れ替える。
     * PlugWiki の downloads/&lt;サーバー ID&gt;/&lt;プラグイン名&gt;/&lt;ファイル名&gt; に置かれ、/dl/ で配られる。
     * ファイルを写す（中継モードならメインの Wiki へ送る）ので、裏のスレッドで行い、すぐ戻る。
     * 渡したファイルは、終わるまで消したり書き換えたりしない。
     *
     * @param file ファイル名（例: "pack.zip"）。英数字と . _ - で、.zip で終わるもの。頭に自分のプラグイン名が付く
     * @return 終わると {@link Download} になる。PlugWiki が無ければ null。
     *         名前が悪い・zip でない・大きすぎるときは IllegalArgumentException、
     *         PlugWiki が古い・メインの Wiki に届かないときは IllegalStateException で失敗する
     */
    public java.util.concurrent.CompletableFuture<Download> putDownload(String file, Path zip) {
        String name = downloadName(file);
        java.util.concurrent.CompletableFuture<Download> result = new java.util.concurrent.CompletableFuture<>();
        if (worker.isShutdown()) {
            result.completeExceptionally(new IllegalStateException("PlugWikiClient は閉じています"));
            return result;
        }
        worker.execute(() -> {
            try {
                result.complete(toDownload(invoke("putDownload", new Class<?>[]{String.class, Path.class}, name, zip)));
            } catch (RuntimeException e) {
                result.completeExceptionally(e);
            }
        });
        return result;
    }

    /**
     * プレイヤーに渡す、一時的なダウンロードの URL（3 回まで、30 分の間だけ落とせる）。
     * PlugWiki は既定で、この URL でしか zip を配らない（URL を知っているだけの人には配らない）。
     * プレイヤーに送るたびに作る。通信しないので、メインスレッドから呼んでよい。
     *
     * @return URL。PlugWiki が無い・古いときは null（自分で配る）
     */
    public String downloadUrl(String file) {
        return downloadUrl(file, 3, java.time.Duration.ofMinutes(30));
    }

    /**
     * [player] 用の一時的な URL（3 回まで、30 分の間）。その人がこの URL で落とすと {@link #onDownloaded} に届く
     * （チャットにリンクを出して、ブラウザーで落としてもらうときにも使える）。
     *
     * @return URL。PlugWiki が無い・古いときは null（自分で配る）
     */
    public String downloadUrl(String file, java.util.UUID player) {
        return downloadUrl(file, 3, java.time.Duration.ofMinutes(30), player);
    }

    /** {@link #downloadUrl(String, java.util.UUID)} の回数と期限を決める版 */
    public String downloadUrl(String file, int maxUses, java.time.Duration validFor, java.util.UUID player) {
        String name = downloadName(file);
        try {
            Object r = invoke("downloadUrl", new Class<?>[]{String.class, int.class, java.time.Duration.class, java.util.UUID.class},
                    name, maxUses, validFor, player);
            return r instanceof String s ? s : null;
        } catch (IllegalStateException e) {
            if (e.getCause() instanceof NoSuchMethodException) return null; // PlugWiki が古い
            throw e;
        }
    }

    /**
     * プレイヤー用の URL（{@link #downloadUrl(String, java.util.UUID)}）で、このプラグインの zip が落とされた。
     *
     * @param player    URL を出したプレイヤー（使ったのが本人とは限らない）
     * @param file      ファイル名（例: "pack.zip"）
     * @param sha1      落とした版の SHA-1（パックを入れ替えたあと、古い版を持っている人を見分ける）
     * @param completed 最後まで送れたか（false なら途中で切れた）
     * @param bytes     送ったバイト数
     * @param at        送り終えた（切れた）日時
     */
    public record DownloadUsed(java.util.UUID player, String file, String sha1, boolean completed, long bytes, java.time.Instant at) {
    }

    private final List<java.util.function.Consumer<Object>> downloadListeners = new java.util.concurrent.CopyOnWriteArrayList<>();

    /**
     * プレイヤー用の URL で、このプラグインの zip が落とされたら [listener] を呼ぶ。
     * PlugWiki のスレッドから呼ぶので、プレイヤーに何かするときはメインスレッドに移す。
     * メインの Wiki が別のサーバーなら、数秒遅れて届く。同じ知らせが 2 回届くこともある（中継のサーバーを起動し直した直後など）。
     *
     * @return 受け取れるようになったら true。PlugWiki が無い・古いときは false
     */
    public boolean onDownloaded(java.util.function.Consumer<DownloadUsed> listener) {
        String prefix = plugin.getName() + "/";
        java.util.function.Consumer<Object> raw = event -> {
            try {
                Class<?> c = event.getClass();
                String name = (String) c.getMethod("getName").invoke(event);
                if (!name.startsWith(prefix)) return;
                listener.accept(new DownloadUsed(
                        (java.util.UUID) c.getMethod("getPlayer").invoke(event),
                        name.substring(prefix.length()),
                        (String) c.getMethod("getSha1").invoke(event),
                        (Boolean) c.getMethod("getCompleted").invoke(event),
                        ((Number) c.getMethod("getBytes").invoke(event)).longValue(),
                        (java.time.Instant) c.getMethod("getAt").invoke(event)));
            } catch (ReflectiveOperationException | ClassCastException e) {
                plugin.getLogger().log(Level.WARNING, "[PlugWiki] ダウンロードの知らせを読めません（PlugWiki と版が合っていない可能性があります）", e);
            }
        };
        try {
            if (provider() == null) return false;
            invoke("addDownloadListener", new Class<?>[]{java.util.function.Consumer.class}, raw);
            downloadListeners.add(raw);
            return true;
        } catch (IllegalStateException e) {
            if (e.getCause() instanceof NoSuchMethodException) return false; // PlugWiki が古い
            throw e;
        }
    }

    /**
     * @param maxUses  落とせる回数（1〜100）。マイクラは失敗すると取り直すことがあるので、2〜3 がよい
     * @param validFor 期限（1 秒〜1 日）
     * @return URL。PlugWiki が無い・古いときは null（自分で配る）
     */
    public String downloadUrl(String file, int maxUses, java.time.Duration validFor) {
        String name = downloadName(file);
        try {
            Object r = invoke("downloadUrl", new Class<?>[]{String.class, int.class, java.time.Duration.class}, name, maxUses, validFor);
            return r instanceof String s ? s : null;
        } catch (IllegalStateException e) {
            if (e.getCause() instanceof NoSuchMethodException) return null; // PlugWiki が古い
            throw e;
        }
    }

    /**
     * このサーバーが配っている zip。無い・PlugWiki が無いときは null。
     * 中継モードではネットワーク越しなので、メインスレッドで呼ばない
     */
    public Download getDownload(String file) {
        return toDownload(invoke("getDownload", new Class<?>[]{String.class}, downloadName(file)));
    }

    /** 配布をやめて消す（裏で行う。前に頼んだ putDownload が終わってから消す） */
    public void deleteDownload(String file) {
        String name = downloadName(file);
        submit(() -> invoke("deleteDownload", new Class<?>[]{String.class}, name));
    }

    /** "pack.zip" → "プラグイン名/pack.zip" */
    private String downloadName(String file) {
        String f = trimSlashes(file);
        if (f.isEmpty() || f.contains("/")) throw new IllegalArgumentException("ファイル名だけを指定してください（例: \"pack.zip\"）: " + file);
        return plugin.getName() + "/" + f;
    }

    /** PlugWiki の DownloadInfo を、クラスを参照せずに読む */
    private static Download toDownload(Object info) {
        if (info == null) return null;
        try {
            Class<?> c = info.getClass();
            return new Download(
                    (String) c.getMethod("getServer").invoke(info),
                    (String) c.getMethod("getName").invoke(info),
                    (String) c.getMethod("getUrl").invoke(info),
                    (String) c.getMethod("getSha1").invoke(info),
                    ((Number) c.getMethod("getSize").invoke(info)).longValue(),
                    (java.time.Instant) c.getMethod("getUpdatedAt").invoke(info));
        } catch (ReflectiveOperationException | ClassCastException e) {
            throw new IllegalStateException("PlugWiki の DownloadInfo を読めません（PlugWiki と版が合っていない可能性があります）", e);
        }
    }

    /** onDisable で呼ぶ。送信待ちを最大 5 秒待ってから止める */
    @Override
    public void close() {
        for (java.util.function.Consumer<Object> l : downloadListeners) {
            try {
                invoke("removeDownloadListener", new Class<?>[]{java.util.function.Consumer.class}, l);
            } catch (RuntimeException ignored) {
                // PlugWiki が先に止まっていても構わない
            }
        }
        downloadListeners.clear();
        worker.shutdown();
        try {
            worker.awaitTermination(5, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    // ---- 中身 ----

    private void publishResourcesNow() {
        Path jar;
        try {
            jar = Path.of(plugin.getClass().getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (URISyntaxException | RuntimeException e) {
            plugin.getLogger().log(Level.WARNING, "[PlugWiki] jar の場所が分からないので wiki/ を送れません", e);
            return;
        }
        int pages = 0, files = 0;
        try (JarFile file = new JarFile(jar.toFile())) {
            Enumeration<JarEntry> entries = file.entries();
            while (entries.hasMoreElements()) {
                JarEntry e = entries.nextElement();
                String name = e.getName();
                if (e.isDirectory() || !name.startsWith(RESOURCE_DIR)) continue;
                String rel = name.substring(RESOURCE_DIR.length());
                String ext = rel.substring(rel.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
                try (InputStream in = file.getInputStream(e)) {
                    byte[] bytes = in.readAllBytes();
                    if (ext.equals("md")) {
                        String page = rel.substring(0, rel.length() - 3);
                        if (page.equals("index")) page = "";
                        String text = new String(bytes, StandardCharsets.UTF_8);
                        if (text.startsWith("\uFEFF")) text = text.substring(1);
                        String path = page.startsWith(COMMANDS_DIR)
                                ? commandName(page.substring(COMMANDS_DIR.length()))
                                : fullName(page);
                        if (page.startsWith(PARTS_DIR)) {
                            if (!PART_SUMMARY.matcher(text).find()) {
                                plugin.getLogger().warning("[PlugWiki] 部品 wiki/" + rel + " に概要がありません。先頭に ---（改行）summary: 概要（改行）--- を書いてください");
                            }
                            // 部品は人が編集しないので、いつもプラグインの内容で置き換える
                            invoke("putPage", new Class<?>[]{String.class, String.class}, path, text.replace("{{root}}", root));
                        } else {
                            publishPage(path, text.replace("{{root}}", root));
                        }
                        pages++;
                    } else if (IMAGE_EXTENSIONS.contains(ext)) {
                        invoke("putFile", new Class<?>[]{String.class, byte[].class}, fullName(rel), bytes);
                        files++;
                    }
                }
            }
        } catch (IOException e) {
            plugin.getLogger().log(Level.WARNING, "[PlugWiki] wiki/ を読めませんでした", e);
            return;
        }
        if (isAvailable()) plugin.getLogger().info("[PlugWiki] " + root + " に " + pages + " ページ・画像 " + files + " 枚を送りました");
    }

    /**
     * 説明ページは publishPage で送る（Wiki で人が編集していれば、そちらが優先される）。
     * publishPage が無い古い PlugWiki には putPage で送る。
     */
    private void publishPage(String path, String text) {
        try {
            invoke("publishPage", new Class<?>[]{String.class, String.class}, path, text);
        } catch (IllegalStateException e) {
            if (!(e.getCause() instanceof NoSuchMethodException)) throw e;
            invoke("putPage", new Class<?>[]{String.class, String.class}, path, text);
        }
    }

    private void submit(Runnable task) {
        if (worker.isShutdown()) return;
        worker.execute(() -> {
            try {
                task.run();
            } catch (RuntimeException e) {
                plugin.getLogger().log(Level.WARNING, "[PlugWiki] Wiki への書き込みに失敗しました: " + e.getMessage(), e);
            }
        });
    }

    /** PlugWiki の PlugWikiApi を、クラスを参照せずに探す（プラグインの形式に関係なく見つかる） */
    private Object provider() {
        for (Class<?> service : Bukkit.getServicesManager().getKnownServices()) {
            if (!service.getName().equals(API)) continue;
            RegisteredServiceProvider<?> reg = Bukkit.getServicesManager().getRegistration(service);
            if (reg != null) return reg.getProvider();
        }
        return null;
    }

    private Object invoke(String method, Class<?>[] types, Object... args) {
        Object provider = provider();
        if (provider == null) {
            if (!warnedMissing) {
                warnedMissing = true;
                plugin.getLogger().info("[PlugWiki] PlugWiki が見つからないので、Wiki には送りません");
            }
            return null;
        }
        warnedMissing = false;
        try {
            Method m = provider.getClass().getMethod(method, types);
            return m.invoke(provider, args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) throw re;
            throw new IllegalStateException(cause);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("PlugWiki の " + method + " を呼べません（PlugWiki が古い可能性があります）", e);
        }
    }

    private static String trimSlashes(String s) {
        String t = s == null ? "" : s.trim();
        while (t.startsWith("/")) t = t.substring(1);
        while (t.endsWith("/")) t = t.substring(0, t.length() - 1);
        return t;
    }
}
