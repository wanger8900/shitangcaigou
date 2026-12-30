package com.canteen.purchase.calc

import org.json.JSONObject

/**
 * 物品分类口径与纯决策逻辑（不依赖 Android / Room，便于 JVM 单测）。
 *
 * 内置分类固定为：水产类、肉类、米面粮油、其他；采购页允许用户新增自定义分类。
 * 不按关键词推断、不合并近义词/异体写法（如「廋肉」与「瘦肉」各自独立）。
 * 品名归一化只移除所有空白字符（含换行、全角空格），原文仍保存与展示。
 */
object ItemCategories {
    const val AQUATIC = "水产类"
    const val MEAT = "肉类"
    const val GRAIN_OIL = "米面粮油"
    const val OTHER = "其他"

    /** 内置分类列表，顺序即界面展示顺序。 */
    val BUILTIN_CATEGORIES: List<String> = listOf(AQUATIC, MEAT, GRAIN_OIL, OTHER)

    /** 分类名称最大长度（含自定义分类）。 */
    const val MAX_CATEGORY_LENGTH = 20

    /** 移除品名中所有空白字符（空格、制表、换行、回车、全角空格等），用于字典精确匹配。 */
    fun normalizeName(raw: String?): String {
        if (raw == null) return ""
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            if (!ch.isWhitespace() && ch != ' ' && ch != '　') sb.append(ch)
        }
        return sb.toString()
    }

    /**
     * 分类归一化：仅做非空与长度处理，不校验是否属于内置枚举（允许自定义分类）。
     * 空白归「其他」；超长截断到 [MAX_CATEGORY_LENGTH]。
     */
    fun normalizeCategory(raw: String?): String {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return OTHER
        return if (value.length > MAX_CATEGORY_LENGTH) value.substring(0, MAX_CATEGORY_LENGTH) else value
    }

    fun isBuiltin(category: String): Boolean = normalizeCategory(category) in BUILTIN_CATEGORIES

    /** 工作簿默认字典：内置分类、归一化名→分类映射、原始行数统计、唯一物品数。 */
    data class ItemCategoryDefaults(
        val categories: List<String> = emptyList(),
        val mapping: Map<String, String> = emptyMap(),
        val rowCounts: Map<String, Int> = emptyMap(),
        val uniqueItemCount: Int = 0
    ) {
        val isEmpty: Boolean get() = mapping.isEmpty()
    }

    /** 解析资产/测试资源里的分类字典 JSON；解析失败由调用方回落空字典。 */
    fun parseDefaults(json: JSONObject): ItemCategoryDefaults {
        val categories = json.optJSONArray("categories")?.let { arr ->
            (0 until arr.length()).map { arr.optString(it).trim() }.filter { it.isNotEmpty() }
        } ?: emptyList()
        val mapping = HashMap<String, String>()
        json.optJSONObject("mapping")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val rawKey = keys.next()
                mapping[normalizeName(rawKey)] = normalizeCategory(obj.optString(rawKey))
            }
        }
        val rowCounts = HashMap<String, Int>()
        json.optJSONObject("row_counts")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                rowCounts[key] = obj.optInt(key)
            }
        }
        return ItemCategoryDefaults(
            categories = categories,
            mapping = mapping,
            rowCounts = rowCounts,
            uniqueItemCount = json.optInt("unique_item_count", mapping.size)
        )
    }

    /** 按品名查默认字典；未命中返回 null。 */
    fun categoryForName(name: String, defaults: Map<String, String>): String? {
        val key = normalizeName(name)
        if (key.isEmpty()) return null
        return defaults[key]
    }

    /**
     * 常用物品默认分类记忆决策（纯函数，便于 JVM 单测）。
     *
     * 优先级：用户已保存分类 > 工作簿默认字典 > 其他。
     *
     * - 已有物品（[oldCategory] 非空）：
     *   - 用户明确勾选「记住为默认」（[remember] = true）：覆盖为本次分类；
     *   - 未勾选：保留旧分类，不能被表单默认值「其他」或临时改动静默覆盖。
     * - 新物品（[oldCategory] 为空）：
     *   - 勾选记住：使用本次选择的分类；
     *   - 未勾选：不把本次手动选择写成默认分类，回落字典命中，仍未命中归「其他」。
     *
     * @param name 品名，仅用于回查默认字典
     * @param oldCategory 常用物品中保存的旧分类，可能为 null/空白
     * @param incomingCategory 本次录入表单里的分类
     * @param remember 用户是否勾选记住为该物品默认分类
     * @param defaults 归一化名→分类默认字典
     */
    fun resolveCommonCategory(
        name: String,
        oldCategory: String?,
        incomingCategory: String?,
        remember: Boolean,
        defaults: Map<String, String>
    ): String {
        val oldPresent = !oldCategory.isNullOrBlank()
        if (oldPresent) {
            return if (remember) normalizeCategory(incomingCategory) else normalizeCategory(oldCategory)
        }
        if (remember) return normalizeCategory(incomingCategory)
        return categoryForName(name, defaults) ?: OTHER
    }
}
