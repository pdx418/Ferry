package com.lsdlite

import com.lsdlite.model.Favorite
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「常用电脑」去重逻辑的回归测试。
 *
 * 这段逻辑踩过两次坑，都是同一个根因：**拿会变的东西当身份键**。
 *
 * 第一次：按名字去重 -> 两台同名电脑互相覆盖，只能记住一台。
 * 第二次：按指纹去重 -> 同一台电脑换网络（IP 变、指纹不变）时，
 *         旧 IP 那条被删掉，回到原网络就找不到那台了。
 *
 * 现在的规则：**只按 ip:port 去重**。
 *   - 同一个地址 -> 更新那条
 *   - 不同地址   -> 新增一条，同一台电脑的多个 IP 并存
 *
 * 这里把 view 层的 filterNot 表达式单独抽出来测，
 * 因为 ViewModel 依赖 Android Context，JVM 上跑不了。
 */
class FavoriteDedupTest {

    /** 复刻 MainViewModel.rememberFavorite 里的去重 + 追加。 */
    private fun remember(list: List<Favorite>, entry: Favorite): List<Favorite> =
        list.filterNot { old -> old.ip == entry.ip && old.port == entry.port } + entry

    private fun fav(label: String, ip: String, fp: String = "") =
        Favorite(label = label, ip = ip, port = 53317, fingerprint = fp)

    @Test
    fun same_address_updates_in_place() {
        val old = listOf(fav("TST", "172.22.10.48", "AAA"))
        val merged = remember(old, fav("TST-renamed", "172.22.10.48", "BBB"))

        assertEquals("同一个地址应该只留一条", 1, merged.size)
        assertEquals("名字应该被刷新", "TST-renamed", merged[0].label)
        assertEquals("指纹应该被刷新", "BBB", merged[0].fingerprint)
    }

    @Test
    fun same_computer_different_ip_keeps_both() {
        // 用户实际场景：公司用以太网 172，回家换热点 10.51
        val after175 = listOf(fav("TST", "172.22.10.48", "SAME_FP"))
        val merged = remember(after175, fav("TST", "10.15.20.8", "SAME_FP"))

        assertEquals("同一台电脑的两个 IP 都要保留", 2, merged.size)
        assertEquals("172.22.10.48", merged[0].ip)
        assertEquals("10.15.20.8", merged[1].ip)
    }

    @Test
    fun fingerprint_is_not_used_as_identity() {
        // 关键回归：指纹相同**不能**触发覆盖。
        // 曾经的实现是 `sameByFp || sameByAddr`，这条会失败。
        val old = listOf(fav("PC", "1.1.1.1", "FINGERPRINT"))
        val merged = remember(old, fav("PC", "2.2.2.2", "FINGERPRINT"))

        assertEquals(2, merged.size)
        assertTrue("旧那条必须还在", merged.any { it.ip == "1.1.1.1" })
    }

    @Test
    fun label_is_not_used_as_identity() {
        // 两台不同电脑碰巧同名，都要保留。
        val old = listOf(fav("Windows", "1.1.1.1", "FP1"))
        val merged = remember(old, fav("Windows", "2.2.2.2", "FP2"))

        assertEquals(2, merged.size)
    }

    @Test
    fun different_port_is_different_entry() {
        val old = listOf(Favorite("PC", "1.1.1.1", 53317))
        val merged = remember(old, Favorite("PC", "1.1.1.1", 53318))

        assertEquals("端口不同算两条", 2, merged.size)
    }

    @Test
    fun remembering_same_address_twice_does_not_grow() {
        var list = emptyList<Favorite>()
        repeat(5) { list = remember(list, fav("TST", "172.22.10.48", "FP")) }

        assertEquals("反复点记住同一个地址，不能越攒越多", 1, list.size)
    }

    @Test
    fun multiple_networks_accumulate_but_are_bounded_by_addresses() {
        // 三次换网络 -> 三条，各自独立
        var list = emptyList<Favorite>()
        list = remember(list, fav("TST", "172.22.10.48", "FP"))
        list = remember(list, fav("TST", "10.15.20.8", "FP"))
        list = remember(list, fav("TST", "192.168.43.1", "FP"))

        assertEquals(3, list.size)
        assertEquals(
            setOf("172.22.10.48", "10.15.20.8", "192.168.43.1"),
            list.map { it.ip }.toSet(),
        )
    }
}
