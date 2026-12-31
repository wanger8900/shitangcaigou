package com.canteen.purchase.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R6-C4：批量比对决策测试。
 * 统计“需要逐单详情补查”的单据数；本地无变更历史时不得对全部单据逐单 GET 详情。
 */
class ReviewBatchMatcherTest {

    private fun item(
        effective: Int,
        event: Int,
        weekly: String? = "confirmed",
        owner: String? = "buyer_a",
        voided: Boolean = false
    ) = ReviewBatchMatcher.BatchItem(effective, event, weekly, owner, voided)

    private fun local(effective: Int, event: Int, weekly: String? = "confirmed") =
        ReviewBatchMatcher.LocalSnapshot(effective, event, weekly)

    /** 统计给定集合下需要逐单详情补查的数量。 */
    private fun countDetails(
        locals: Map<String, ReviewBatchMatcher.LocalSnapshot?>,
        items: Map<String, ReviewBatchMatcher.BatchItem?>,
        owner: String = "buyer_a"
    ): Int = locals.keys.count { ReviewBatchMatcher.needsDetail(locals[it], items[it], owner) }

    @Test
    fun `zero orders need no detail`() {
        val locals = emptyMap<String, ReviewBatchMatcher.LocalSnapshot?>()
        val items = emptyMap<String, ReviewBatchMatcher.BatchItem?>()
        assertEquals(0, countDetails(locals, items))
    }

    @Test
    fun `one hundred unchanged orders skip detail`() {
        val locals = (1..100).associate { "O-$it" to local(3, 7, "confirmed") }
        val items = (1..100).associate { "O-$it" to item(3, 7, "confirmed") }
        assertEquals(0, countDetails(locals, items))
    }

    @Test
    fun `five hundred unchanged orders skip detail`() {
        val locals = (1..500).associate { "O-$it" to local(2, 5, "pending") }
        val items = (1..500).associate { "O-$it" to item(2, 5, "pending") }
        assertEquals(0, countDetails(locals, items))
    }

    @Test
    fun `missing local snapshot fetches detail`() {
        val locals = mapOf("O-1" to null)
        val items = mapOf("O-1" to item(3, 7))
        assertEquals(1, countDetails(locals, items))
    }

    @Test
    fun `batch not covering order fetches detail`() {
        val locals = mapOf("O-1" to local(3, 7))
        val items = emptyMap<String, ReviewBatchMatcher.BatchItem?>()
        assertEquals(1, countDetails(locals, items))
    }

    @Test
    fun `effective version changed fetches detail`() {
        val locals = mapOf("O-1" to local(3, 7))
        val items = mapOf("O-1" to item(4, 7))
        assertEquals(1, countDetails(locals, items))
    }

    @Test
    fun `event version changed fetches detail`() {
        val locals = mapOf("O-1" to local(3, 7))
        val items = mapOf("O-1" to item(3, 9))
        assertEquals(1, countDetails(locals, items))
    }

    @Test
    fun `void flag alone requires the latest review`() {
        val before = local(1, 2)
        val after = item(1, 2, voided = true)
        assertFalse(ReviewBatchMatcher.unchanged(before, after))
        assertTrue(ReviewBatchMatcher.unchanged(before.copy(voided = true), after))
    }

    @Test
    fun `weekly status changed fetches detail`() {
        val locals = mapOf("O-1" to local(3, 7, "confirmed"))
        val items = mapOf("O-1" to item(3, 7, "pending"))
        assertEquals(1, countDetails(locals, items))
    }

    @Test
    fun `other owner item skipped and treated as detail`() {
        val locals = mapOf("O-1" to local(3, 7))
        val items = mapOf("O-1" to item(3, 7, owner = "buyer_b"))
        assertTrue(ReviewBatchMatcher.needsDetail(locals["O-1"], items["O-1"], "buyer_a"))
    }

    @Test
    fun `owner null treated as shared scope and matches`() {
        assertTrue(ReviewBatchMatcher.ownerMatches(null, "buyer_a"))
        assertTrue(ReviewBatchMatcher.ownerMatches("", "buyer_a"))
        assertFalse(ReviewBatchMatcher.ownerMatches("buyer_b", "buyer_a"))
    }
}
