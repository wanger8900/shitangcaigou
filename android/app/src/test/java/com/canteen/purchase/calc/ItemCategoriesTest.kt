package com.canteen.purchase.calc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject

/**
 * 物品分类纯逻辑 JVM 单测：字典加载、归一化、记忆决策。
 * 字典来自测试资源 item_category_defaults.json（与安卓 assets 同源，380 项）。
 */
class ItemCategoriesTest {

    private fun loadDefaults(): ItemCategories.ItemCategoryDefaults {
        val stream = javaClass.getResourceAsStream("/item_category_defaults.json")
            ?: error("缺少测试资源 item_category_defaults.json")
        val text = stream.bufferedReader().use { it.readText() }
        return ItemCategories.parseDefaults(JSONObject(text))
    }

    @Test
    fun dictionaryHasExpectedCategoriesAndCounts() {
        val defaults = loadDefaults()
        assertEquals(listOf("水产类", "肉类", "米面粮油", "其他"), defaults.categories)
        assertEquals(380, defaults.uniqueItemCount)
        assertEquals(380, defaults.mapping.size)
        val byCategory = defaults.mapping.values.groupingBy { it }.eachCount()
        assertEquals(20, byCategory["水产类"])
        assertEquals(42, byCategory["肉类"])
        assertEquals(12, byCategory["米面粮油"])
        assertEquals(306, byCategory["其他"])
    }

    @Test
    fun normalizeNameRemovesAllWhitespaceIncludingNewline() {
        assertEquals("瘦肉", ItemCategories.normalizeName(" 瘦 肉\n"))
        assertEquals("大米", ItemCategories.normalizeName("\t大　米　"))
        assertNull(ItemCategories.categoryForName("   ", defaultsMap()))
    }

    @Test
    fun dictionaryLookupIgnoresWhitespaceAndKeepsSynonymsIndependent() {
        val defaults = loadDefaults()
        // 带空白/换行的品名仍能命中字典。
        assertEquals("肉类", ItemCategories.categoryForName(" 瘦 肉\n", defaults.mapping))
        assertEquals("米面粮油", ItemCategories.categoryForName("大 米", defaults.mapping))
        // 「廋肉」与「瘦肉」是两个独立键，不合并、不改写。
        assertEquals("肉类", defaults.mapping["廋肉"])
        assertEquals("肉类", defaults.mapping["瘦肉"])
        assertTrue(defaults.mapping.containsKey("廋肉"))
        assertTrue(defaults.mapping.containsKey("瘦肉"))
        assertFalse(defaults.mapping.containsKey("瘦 肉"))
        // 未命中物品回落 null，由调用方归「其他」。
        assertNull(ItemCategories.categoryForName("虚构不存在的物品", defaults.mapping))
    }

    @Test
    fun normalizeCategoryFallsBackToOtherAndAllowsCustom() {
        assertEquals("其他", ItemCategories.normalizeCategory(null))
        assertEquals("其他", ItemCategories.normalizeCategory("   "))
        // 非空未知分类不做枚举拒绝，原样保留（允许自定义分类）。
        assertEquals("未知分类", ItemCategories.normalizeCategory("未知分类"))
        assertEquals("肉类", ItemCategories.normalizeCategory("肉类"))
        // 自定义分类不被枚举拒绝。
        assertEquals("土特产", ItemCategories.normalizeCategory(" 土特产 "))
        // 超长截断到 20 字。
        val long = "分类".repeat(15)
        assertEquals(20, ItemCategories.normalizeCategory(long).length)
    }

    @Test
    fun existingItemKeepsSavedCategoryWhenNotRemembered() {
        val defaults = emptyMap<String, String>()
        // 已有物品未勾选记住：表单默认「其他」不能把旧分类降级。
        val kept = ItemCategories.resolveCommonCategory(
            name = "牛肉", oldCategory = "肉类", incomingCategory = "其他",
            remember = false, defaults = defaults
        )
        assertEquals("肉类", kept)
        // 已有物品勾选记住：覆盖为本次选择。
        val overwritten = ItemCategories.resolveCommonCategory(
            name = "牛肉", oldCategory = "肉类", incomingCategory = "水产类",
            remember = true, defaults = defaults
        )
        assertEquals("水产类", overwritten)
    }

    @Test
    fun newItemUsesChoiceWhenRememberedOtherwiseDictionaryOrOther() {
        val defaults = mapOf("白菜" to "其他", "带鱼" to "水产类")
        // 新物品勾选记住：使用本次选择。
        val remembered = ItemCategories.resolveCommonCategory(
            name = "鸡蛋", oldCategory = null, incomingCategory = "土特产",
            remember = true, defaults = defaults
        )
        assertEquals("土特产", remembered)
        // 新物品未勾选：不把本次手动选择写成默认，回落字典命中。
        val dictFallback = ItemCategories.resolveCommonCategory(
            name = "带鱼", oldCategory = null, incomingCategory = "肉类",
            remember = false, defaults = defaults
        )
        assertEquals("水产类", dictFallback)
        // 新物品未勾选且字典未命中：归「其他」。
        val other = ItemCategories.resolveCommonCategory(
            name = "虚构物品", oldCategory = "", incomingCategory = "肉类",
            remember = false, defaults = defaults
        )
        assertEquals("其他", other)
    }

    private fun defaultsMap() = loadDefaults().mapping
}
