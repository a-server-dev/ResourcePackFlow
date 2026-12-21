package com.eastcompany.eastsub.resourcePackFlow.api;

import org.bukkit.entity.Player;

import java.util.List;
import java.util.UUID;

/**
 * 他のプラグインから、プレイヤーのアドオン（追加パック）の ON/OFF を変えたり、リソースパックを送ったりする API。
 *
 * <p>Bukkit の ServicesManager から取る。ResourcePackFlow の jar を compileOnly にし、
 * plugin.yml に {@code softdepend: [ResourcePackFlow]} を書く。</p>
 *
 * <pre>
 * ResourcePackFlowApi rp = Bukkit.getServicesManager().load(ResourcePackFlowApi.class);
 * if (rp != null) {
 *     // ずっと ON にして、すぐ送り直す（本人の設定に保存される）
 *     rp.setAddonEnabled(player.getUniqueId(), "casino", true, true);
 *
 *     // ログアウトまでだけ ON にして、すぐ送り直す（本人の設定は変えない）
 *     rp.setAddonTemporarily(player, "casino", true);
 *     // ...終わったら、本人の設定に戻して送り直す
 *     rp.clearTemporaryAddons(player, true);
 *
 *     // 設定は変えずに、今の設定のパックを今すぐ送る（/rpf apply と同じ）
 *     rp.applyNow(player);
 * }
 * </pre>
 *
 * <ul>
 *   <li>アドオンの ID は、addons フォルダーの zip のファイル名から .zip を取ったもの（例: casino.zip → "casino"）</li>
 *   <li>どのスレッドから呼んでもよい。パックを送るのはメインスレッドに移して行う</li>
 *   <li>パックを送ると、本体と、そのプレイヤーにとって ON のアドオンを、まとめて送り直す
 *       （同じ版を持っていれば、マイクラはダウンロードし直さない）</li>
 * </ul>
 */
public interface ResourcePackFlowApi {

    /** 今あるアドオンの ID（ID 順） */
    List<String> getAddonIds();

    /** そのプレイヤーにとって ON か（一時的な ON/OFF、本人の設定、アドオンの初期状態の順に見る）。無いアドオンなら false */
    boolean isAddonEnabled(UUID player, String addonId);

    /**
     * アドオンを、ずっと ON/OFF にする（本人の設定に保存する。/rpf setting で本人が変えたのと同じ）。
     * そのアドオンを一時的に ON/OFF にしていれば、それはやめる。
     *
     * @param applyNow true ならすぐパックを送り直す（オフラインなら送らない）。false なら保存だけ（次に送ったとき・入ったときに反映）
     * @return 変えたら true。そのアドオンが無ければ false
     */
    boolean setAddonEnabled(UUID player, String addonId, boolean enabled, boolean applyNow);

    /**
     * アドオンを、ログアウトまでだけ ON/OFF にして、すぐパックを送り直す（本人の設定には保存しない）。
     * 次に入ったときは、本人の設定に戻っている。本人が /rpf setting でそのアドオンを選び直したら、本人の選択が使われる。
     *
     * @return 変えたら true。そのアドオンが無い・プレイヤーがオフラインなら false
     */
    boolean setAddonTemporarily(Player player, String addonId, boolean enabled);

    /**
     * 一時的な ON/OFF を全部やめて、本人の設定に戻す。
     *
     * @param applyNow true なら、やめたものがあったときに、すぐパックを送り直す
     * @return 一時的に ON/OFF にしていたものがあれば true
     */
    boolean clearTemporaryAddons(Player player, boolean applyNow);

    /**
     * 設定は変えずに、今の設定（本体と ON のアドオン）のパックを今すぐ送る。ログインしたときの設定には関係なく送る（/rpf apply と同じ）。
     *
     * @return 送り始めたら true。パックがまだ作られていない・オフライン・配る URL が無いときは false
     */
    boolean applyNow(Player player);
}
