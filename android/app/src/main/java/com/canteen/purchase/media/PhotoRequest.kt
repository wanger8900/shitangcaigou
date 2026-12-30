package com.canteen.purchase.media

/** 一次拍照/相册导入要关联的位置。 */
data class PhotoRequest(
    val orderNo: String,
    val lineNo: Int?,
    val reweighVersion: Int?,
    val category: String
)

object PhotoCategories {
    const val RECEIPT = "小票"
    const val PAYMENT = "付款截图"
    const val GOODS = "实物"
    const val SCALE = "秤面"
    const val REWEIGH = "复称照"

    const val SOURCE_CAMERA = "相机拍摄"
    const val SOURCE_GALLERY = "相册导入"

    val orderLevel = listOf(RECEIPT, PAYMENT)
    val lineLevel = listOf(GOODS, SCALE, REWEIGH)
}