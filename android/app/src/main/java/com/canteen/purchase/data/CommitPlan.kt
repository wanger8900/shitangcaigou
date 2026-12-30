package com.canteen.purchase.data

/**
 * R9-A01 保存事务的回滚/清理清单纯决策（可 JVM 单测，不触达文件系统与框架）。
 *
 * 口径：
 * - 成品文件在数据库提交前完成暂存/解码/采样/水印/哈希；数据库提交失败时，只清理本轮新产生的成品，
 *   不删除历史既有文件，不改写订单/复称/金额。
 * - 数据库提交成功后，后续通知/调度/自动续传失败不得回滚已保存订单与照片；此时清理清单为空。
 * - 同一单号已存在正式单时复用既有记录，双击/重复提交不新增第二单。
 */
object CommitPlan {

    /** 本轮暂存的本地成品；[isNew]=false 表示历史既有文件，失败清理时不得删除。 */
    data class StagedFile(val path: String, val isNew: Boolean)

    /** 数据库提交失败：返回本轮新产生、需要清理的成品路径；历史既有文件不在清单内。 */
    fun filesToCleanupOnFailure(staged: List<StagedFile>): List<String> =
        staged.filter { it.isNew }.map { it.path }.distinct()

    /** 数据库提交成功：通知/调度失败不回滚，不清理任何已保存成品。 */
    fun filesToCleanupAfterSuccess(): List<String> = emptyList()

    /** 幂等：已存在正式单则复用，不新增第二单。 */
    fun reuseExistingFormal(existingIsFormal: Boolean): Boolean = existingIsFormal

    /**
     * 待传队列是否需要为本轮新建记录入队：仅当记录归属于当前登录采购人（owner 非空）时入队；
     * 未归属旧资料等待显式认领，不自动入队。
     */
    fun shouldQueue(owner: String?): Boolean = owner != null
}
