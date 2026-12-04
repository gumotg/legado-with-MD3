package io.legado.app.domain.model

/** 一次对账 / 批量同步的结果，供 UI 只提示必要的信息。 */
data class VaultReconcileResult(
    /** 本轮新搬进保险箱的书数 */
    val vaulted: Int = 0,
    /** 被搬回原位置的书数 */
    val restored: Int = 0,
    /** 应该搬回但写不进目标路径，仍留在保险箱里 */
    val restoreFailed: Int = 0,
    /** 应当入柜但搬家失败，文件仍在原位置（未写库，下次再试） */
    val vaultFailed: Int = 0,
    /** 数据库状态被修正（文件丢失后清空 vaultFileUrl）的条数 */
    val repaired: Int = 0,
)
