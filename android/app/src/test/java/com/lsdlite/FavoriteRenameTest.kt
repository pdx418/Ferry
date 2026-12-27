package com.lsdlite

import com.lsdlite.model.Favorite
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「重命名」的回归测试。
 *
 * 核心约束：**用户自己起的名字不能被后台同步覆盖**。
 *
 * 曾经的隐患：syncFavorite 每次探测到设备就用 device.alias 覆盖 label。
 * 用户把「TST」改成「我的台式机」，下次一连接又变回「TST」，
 * 用户会认为「改名没用」。所以引入了 Favorite.custom 标记。
 */
class FavoriteRenameTest {

    private fun fav(label: String, ip: String = "1.1.1.1", custom: Boolean = false) =
        Favorite(label = label, ip = ip, port = 53317, fingerprint = "FP", custom = custom)

    /** 复刻 MainViewModel.renameFavorite 的核心逻辑。 */
    private fun rename(list: List<Favorite>, target: Favorite, newName: String): List<Favorite> {
        val trimmed = newName.trim()
        return list.map { old ->
            if (old.ip != target.ip || old.port != target.port) {
                old
            } else if (trimmed.isEmpty()) {
                old.copy(custom = false)
            } else {
                old.copy(label = trimmed, custom = true)
            }
        }
    }

    /** 复刻 MainViewModel.syncFavorite 对 label 的处理。 */
    private fun syncedLabel(fav: Favorite, detectedAlias: String): String =
        if (fav.custom) fav.label else detectedAlias.ifBlank { fav.label }

    @Test
    fun rename_sets_custom_flag() {
        val out = rename(listOf(fav("TST")), fav("TST"), "我的台式机")
        assertEquals("我的台式机", out[0].label)
        assertTrue("改名后应标记为自定义", out[0].custom)
    }

    @Test
    fun rename_trims_whitespace() {
        val out = rename(listOf(fav("TST")), fav("TST"), "  加空格的名字  ")
        assertEquals("加空格的名字", out[0].label)
    }

    @Test
    fun empty_name_restores_auto_naming() {
        val custom = fav("我的台式机", custom = true)
        val out = rename(listOf(custom), custom, "")
        assertFalse("清空应恢复自动命名", out[0].custom)
        assertEquals("label 暂时保留，下次连接时更新", "我的台式机", out[0].label)
    }

    @Test
    fun custom_name_survives_sync() {
        // 关键回归：改过名之后，设备报上来的 alias 不许把它冲掉
        val renamed = fav("我的台式机", custom = true)
        assertEquals("我的台式机", syncedLabel(renamed, "TST"))
    }

    @Test
    fun auto_name_follows_device_rename() {
        // 没改过名的（custom=false），对方改名后应该跟着变
        val auto = fav("TST", custom = false)
        assertEquals("TST-新名字", syncedLabel(auto, "TST-新名字"))
    }

    @Test
    fun rename_only_touches_the_matching_address() {
        // 同一台电脑有两个 IP（不同网络），改名只该改点中的那一行
        val a = fav("TST", ip = "172.22.10.48")
        val b = fav("TST", ip = "10.15.20.8")
        val out = rename(listOf(a, b), a, "公司电脑")

        assertEquals("公司电脑", out[0].label)
        assertEquals("另一行不该动", "TST", out[1].label)
        assertTrue(out[0].custom)
        assertFalse(out[1].custom)
    }

    @Test
    fun remember_keeps_custom_name_for_same_address() {
        // 复刻 rememberFavorite 里保住自定义名的逻辑
        val existing = fav("我的台式机", ip = "1.1.1.1", custom = true)
        val incoming = fav("TST", ip = "1.1.1.1", custom = false)

        val finalEntry = if (existing.custom) {
            incoming.copy(label = existing.label, custom = true)
        } else {
            incoming
        }
        assertEquals("重记不该冲掉自定义名", "我的台式机", finalEntry.label)
        assertTrue(finalEntry.custom)
    }

    @Test
    fun storage_roundtrip_with_custom_flag() {
        // 复刻 SettingsStore 的序列化/反序列化
        fun encode(list: List<Favorite>): String =
            list.joinToString("\n") { it.label + "\t" + it.ip + "\t" + it.port + "\t" + it.fingerprint + "\t" + (if (it.custom) "1" else "0") }

        fun decode(text: String): List<Favorite> =
            text.lines().mapNotNull { line ->
                val p = line.split('\t')
                if (p.size < 3) return@mapNotNull null
                Favorite(
                    label = p[0].trim(),
                    ip = p[1].trim(),
                    port = p[2].trim().toIntOrNull() ?: 53317,
                    fingerprint = p.getOrNull(3)?.trim().orEmpty(),
                    custom = p.getOrNull(4)?.trim() == "1",
                )
            }

        val src = listOf(fav("我的台式机", custom = true), fav("TST", ip = "2.2.2.2", custom = false))
        val back = decode(encode(src))

        assertEquals(2, back.size)
        assertEquals("我的台式机", back[0].label)
        assertTrue(back[0].custom)
        assertFalse(back[1].custom)
    }

    @Test
    fun legacy_4_field_data_still_loads() {
        // 旧版本存的是 4 段（没有 custom），升级后不能丢数据、也不能报错
        val oldFormat = "TST\t172.22.10.48\t53317\tABCDEF"
        val p = oldFormat.split('\t')
        val decoded = Favorite(
            label = p[0],
            ip = p[1],
            port = p[2].toInt(),
            fingerprint = p[3],
            custom = p.getOrNull(4)?.trim() == "1",
        )
        assertEquals("TST", decoded.label)
        assertFalse("老数据视为自动命名", decoded.custom)
    }
}
