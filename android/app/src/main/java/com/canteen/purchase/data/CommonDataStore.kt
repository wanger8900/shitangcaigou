package com.canteen.purchase.data

import android.content.Context
import com.canteen.purchase.calc.ItemCategories
import com.canteen.purchase.calc.LineForm
import com.canteen.purchase.calc.PurchaseCalculator
import org.json.JSONArray
import org.json.JSONObject

private const val ASSET_DEFAULTS = "item_category_defaults.json"

data class CommonItem(
    val name: String,
    val category: String = ItemCategories.OTHER,
    val unit: String = "斤",
    val usageCount: Int = 0,
    val enabled: Boolean = true,
    val sortOrder: Int = 0,
    val updatedAt: Long = 0L
)

data class CommonMerchant(
    val name: String,
    val contact: String = "",
    val note: String = "",
    val usageCount: Int = 0,
    val sortOrder: Int = 0,
    val updatedAt: Long = 0L
)

data class CommonData(
    val defaultUnit: String = "斤",
    val defaultPayment: String = "微信",
    val items: List<CommonItem> = emptyList(),
    val merchants: List<CommonMerchant> = emptyList(),
    /** 仅无登录账号时用于新单署名；按匿名空间隔离保存，不参与认领或账号归属。 */
    val localDisplayName: String = "",
    /** 用户新增过的自定义分类（内置四类之外），跨物品保留，即使未记住物品也不丢失。 */
    val customCategories: List<String> = emptyList()
) {
    val recentMerchants: List<CommonMerchant>
        get() = merchants.sortedWith(compareByDescending<CommonMerchant> { it.usageCount }.thenBy { it.sortOrder }.thenBy { it.name })
    val recentItems: List<CommonItem>
        get() = items.sortedWith(compareByDescending<CommonItem> { it.usageCount }.thenBy { it.sortOrder }.thenBy { it.name })
    val activeItems: List<CommonItem> get() = recentItems.filter { it.enabled }
    val activeMerchants: List<CommonMerchant> get() = recentMerchants
}

/**
 * 按登录账号隔离保存常用商家、常用物品与录入偏好（SharedPreferences）。
 * 未登录资料归属匿名空间；退出或会话失效后界面只读取空会话/当前账号对应空间，不展示上一账号资料。
 */
class CommonDataStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("canteen_common_profiles", Context.MODE_PRIVATE)

    private fun key(owner: String?): String = "owner_${owner?.trim()?.takeIf { it.isNotEmpty() } ?: "__anonymous__"}"

    /** 工作簿默认字典（归一化名→分类）；资产缺失或解析失败时回落空字典，不阻断录入。 */
    private val defaultsMap: Map<String, String> by lazy {
        runCatching {
            val text = appContext.assets.open(ASSET_DEFAULTS).bufferedReader().use { it.readText() }
            ItemCategories.parseDefaults(JSONObject(text)).mapping
        }.getOrElse { emptyMap() }
    }

    /** 按品名查工作簿默认字典；未命中返回 null。 */
    fun dictionaryCategory(name: String): String? = ItemCategories.categoryForName(name, defaultsMap)

    fun load(owner: String?): CommonData {
        val raw = prefs.getString(key(owner), null) ?: return CommonData()
        return runCatching { parse(JSONObject(raw)) }.getOrElse { CommonData() }
    }

    fun save(owner: String?, data: CommonData) {
        prefs.edit().putString(key(owner), encode(data).toString()).apply()
    }

    fun recordOrder(owner: String?, merchant: String, paymentMethod: String, lines: List<LineForm>) {
        val cleanMerchant = merchant.trim()
        val cleanPayment = paymentMethod.trim()
        if (cleanMerchant.isEmpty() && lines.all { it.name.isBlank() }) return
        val current = load(owner)
        val now = System.currentTimeMillis()
        val existingMerchants = current.merchants.associateBy { it.name }.toMutableMap()
        if (cleanMerchant.isNotEmpty()) {
            val old = existingMerchants[cleanMerchant]
            existingMerchants[cleanMerchant] = (old ?: CommonMerchant(name = cleanMerchant)).copy(
                usageCount = (old?.usageCount ?: 0) + 1,
                updatedAt = now
            )
        }
        val existingItems = current.items.associateBy { it.name }.toMutableMap()
        val customCategories = LinkedHashSet(current.customCategories)
        lines.filter { it.name.isNotBlank() }.forEach { line ->
            val itemName = line.name.trim()
            val old = existingItems[itemName]
            val unit = PurchaseCalculator.displayUnit(line.unit.trim()).ifBlank { current.defaultUnit }
            // 已有物品未勾选记住时保留旧分类；新物品未勾选时回落字典/其他，不把临时选择写成默认。
            val resolvedCategory = ItemCategories.resolveCommonCategory(
                name = itemName,
                oldCategory = old?.category,
                incomingCategory = line.category,
                remember = line.rememberCategory,
                defaults = defaultsMap
            )
            val lineCategory = ItemCategories.normalizeCategory(line.category)
            if (!ItemCategories.isBuiltin(lineCategory)) customCategories.add(lineCategory)
            existingItems[itemName] = (old ?: CommonItem(name = itemName, category = resolvedCategory, unit = unit)).copy(
                // 常用物品沿用已有分类/启停设置；新单位来自本次真实录入，旧单位只读保留显示。
                category = resolvedCategory,
                unit = unit,
                usageCount = (old?.usageCount ?: 0) + 1,
                updatedAt = now
            )
        }
        save(
            owner,
            current.copy(
                defaultPayment = if (cleanPayment.isNotBlank()) cleanPayment else current.defaultPayment,
                merchants = existingMerchants.values.sortedWith(compareByDescending<CommonMerchant> { it.usageCount }.thenBy { it.sortOrder }.thenBy { it.name }),
                items = existingItems.values.sortedWith(compareByDescending<CommonItem> { it.usageCount }.thenBy { it.sortOrder }.thenBy { it.name }),
                customCategories = customCategories.toList()
            )
        )
    }

    fun upsertItem(owner: String?, item: CommonItem) {
        val current = load(owner)
        val old = current.items.firstOrNull { it.name == item.name.trim() }
        val normalizedCategory = ItemCategories.normalizeCategory(item.category)
        val next = (old ?: item).copy(
            name = item.name.trim(),
            category = normalizedCategory,
            unit = PurchaseCalculator.displayUnit(item.unit.trim()).ifBlank { "斤" },
            enabled = item.enabled,
            sortOrder = item.sortOrder,
            updatedAt = System.currentTimeMillis()
        )
        val customCategories = LinkedHashSet(current.customCategories)
        if (!ItemCategories.isBuiltin(normalizedCategory)) customCategories.add(normalizedCategory)
        save(
            owner,
            current.copy(
                items = (current.items.filterNot { it.name == next.name } + next).sortedBy { it.sortOrder },
                customCategories = customCategories.toList()
            )
        )
    }

    /**
     * D03：点常用物品一行直接改名、默认单位、启停；改名原位替换不复制，不覆盖同名，不改历史采购。
     * 返回 null 表示成功，否则为原地提示文案。
     */
    fun modifyItem(owner: String?, originalName: String, rawNewName: String, rawUnit: String, enabled: Boolean): String? {
        val newName = rawNewName.trim()
        if (newName.isEmpty()) return "品名不能为空"
        if (newName.length > 40) return "品名不能超过 40 个字"
        val normalizedUnit = PurchaseCalculator.displayUnit(PurchaseCalculator.normalizeNewUnitInput(rawUnit.trim()))
        if (normalizedUnit.isEmpty()) return "请填写默认单位"
        if (PurchaseCalculator.isLegacyOnlyUnit(normalizedUnit)) return "默认单位请用斤、个、箱、桶、袋、件、瓶、升或自定义单位"
        if (normalizedUnit.length > 8) return "单位名称不能超过 8 个字"
        val current = load(owner)
        val index = current.items.indexOfFirst { it.name == originalName }
        if (index < 0) return "该常用物品已不存在"
        if (newName != originalName && current.items.any { it.name == newName }) return "已有同名物品，不能覆盖"
        val old = current.items[index]
        val updated = old.copy(
            name = newName,
            unit = normalizedUnit,
            enabled = enabled,
            updatedAt = System.currentTimeMillis()
        )
        val nextItems = current.items.toMutableList().also { it[index] = updated }
        save(owner, current.copy(items = nextItems))
        return null
    }

    fun setItemEnabled(owner: String?, name: String, enabled: Boolean) {
        val current = load(owner)
        save(owner, current.copy(items = current.items.map { if (it.name == name) it.copy(enabled = enabled, updatedAt = System.currentTimeMillis()) else it }))
    }

    fun moveItem(owner: String?, name: String, delta: Int) {
        val current = load(owner)
        val ordered = current.items.sortedBy { it.sortOrder }.toMutableList()
        val index = ordered.indexOfFirst { it.name == name }
        val target = index + delta
        if (index < 0 || target !in ordered.indices) return
        val moved = ordered.removeAt(index)
        ordered.add(target, moved)
        save(owner, current.copy(items = ordered.mapIndexed { i, item -> item.copy(sortOrder = i) }))
    }

    /** 新增一个自定义分类（内置四类与「其他」不重复收录）；跨物品保留，不依赖是否记住该物品。 */
    fun addCustomCategory(owner: String?, category: String) {
        val normalized = ItemCategories.normalizeCategory(category)
        if (normalized == ItemCategories.OTHER || ItemCategories.isBuiltin(normalized)) return
        val current = load(owner)
        if (current.customCategories.contains(normalized)) return
        save(owner, current.copy(customCategories = current.customCategories + normalized))
    }

    fun setDefaultUnit(owner: String?, unit: String) {
        val current = load(owner)
        save(owner, current.copy(defaultUnit = unit.trim().ifBlank { "斤" }))
    }

    fun setDefaultPayment(owner: String?, payment: String) {
        val current = load(owner)
        save(owner, current.copy(defaultPayment = payment.trim().ifBlank { "微信" }))
    }

    /** 本机称呼只影响此后新单署名；旧单、草稿原值及服务器归属均不改写。 */
    fun setLocalDisplayName(owner: String?, rawName: String) {
        val safe = rawName.trim().take(20)
        val current = load(owner)
        save(owner, current.copy(localDisplayName = safe))
    }

    fun upsertMerchant(owner: String?, merchant: CommonMerchant) {
        val current = load(owner)
        val old = current.merchants.firstOrNull { it.name == merchant.name.trim() }
        val next = (old ?: merchant).copy(
            name = merchant.name.trim(),
            contact = merchant.contact.trim(),
            note = merchant.note.trim(),
            sortOrder = merchant.sortOrder,
            updatedAt = System.currentTimeMillis()
        )
        save(owner, current.copy(merchants = current.merchants.filterNot { it.name == next.name } + next))
    }

    private fun encode(data: CommonData): JSONObject = JSONObject()
        .put("defaultUnit", data.defaultUnit)
        .put("defaultPayment", data.defaultPayment)
        .put("localDisplayName", data.localDisplayName)
        .put("customCategories", JSONArray().apply { data.customCategories.forEach { put(it) } })
        .put("items", JSONArray().apply {
            data.items.forEach { item ->
                put(
                    JSONObject()
                        .put("name", item.name)
                        .put("category", item.category)
                        .put("unit", item.unit)
                        .put("usageCount", item.usageCount)
                        .put("enabled", item.enabled)
                        .put("sortOrder", item.sortOrder)
                        .put("updatedAt", item.updatedAt)
                )
            }
        })
        .put("merchants", JSONArray().apply {
            data.merchants.forEach { merchant ->
                put(
                    JSONObject()
                        .put("name", merchant.name)
                        .put("contact", merchant.contact)
                        .put("note", merchant.note)
                        .put("usageCount", merchant.usageCount)
                        .put("sortOrder", merchant.sortOrder)
                        .put("updatedAt", merchant.updatedAt)
                )
            }
        })

    private fun parse(obj: JSONObject): CommonData {
        val items = ArrayList<CommonItem>()
        obj.optJSONArray("items")?.let { arr ->
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val name = item.optString("name").trim()
                if (name.isEmpty()) continue
                items.add(
                    CommonItem(
                        name = name,
                        category = ItemCategories.normalizeCategory(item.optString("category")),
                        unit = item.optString("unit", "斤").ifBlank { "斤" },
                        usageCount = item.optInt("usageCount", 0),
                        enabled = item.optBoolean("enabled", true),
                        sortOrder = item.optInt("sortOrder", 0),
                        updatedAt = item.optLong("updatedAt", 0L)
                    )
                )
            }
        }
        val merchants = ArrayList<CommonMerchant>()
        obj.optJSONArray("merchants")?.let { arr ->
            for (i in 0 until arr.length()) {
                val merchant = arr.optJSONObject(i) ?: continue
                val name = merchant.optString("name").trim()
                if (name.isEmpty()) continue
                merchants.add(
                    CommonMerchant(
                        name = name,
                        contact = merchant.optString("contact", ""),
                        note = merchant.optString("note", ""),
                        usageCount = merchant.optInt("usageCount", 0),
                        sortOrder = merchant.optInt("sortOrder", 0),
                        updatedAt = merchant.optLong("updatedAt", 0L)
                    )
                )
            }
        }
        val customCategories = ArrayList<String>()
        obj.optJSONArray("customCategories")?.let { arr ->
            for (i in 0 until arr.length()) {
                val cat = ItemCategories.normalizeCategory(arr.optString(i))
                if (cat != ItemCategories.OTHER && !ItemCategories.isBuiltin(cat)) customCategories.add(cat)
            }
        }
        return CommonData(
            defaultUnit = obj.optString("defaultUnit", "斤").ifBlank { "斤" },
            defaultPayment = obj.optString("defaultPayment", "微信").ifBlank { "微信" },
            items = items,
            merchants = merchants,
            localDisplayName = obj.optString("localDisplayName", "").trim().take(20),
            customCategories = customCategories
        )
    }
}