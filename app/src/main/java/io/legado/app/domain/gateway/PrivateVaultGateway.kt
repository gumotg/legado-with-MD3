package io.legado.app.domain.gateway

import io.legado.app.domain.model.PrivateVaultStatus
import io.legado.app.domain.model.VaultReconcileResult
import kotlinx.coroutines.flow.Flow

/**
 * 私密书籍的文件保险箱。
 *
 * 与 [PrivateContentGateway] 分工：那边判定"UI 是否渲染这本书"，这边负责**实体文件在不在原位置**。
 * 私密分组里的本地书把文件搬进应用私有目录并改名，文件管理器 / 相册 / 其他 App 按原路径都找不到；
 * 离开私密分组时搬回去。
 *
 * 只处理本地书。在线书的正文缓存本来就在应用私有目录下，搬它没有意义。
 *
 * 实现方需保证：搬移在所有入口幂等——同一个 bookUrl 重复调用不会产生副本或丢失。
 */
interface PrivateVaultGateway {

    /** 当前在保险箱里的书的 bookUrl 集合，供书架/详情页显示状态 */
    fun flowVaultBookUrls(): Flow<Set<String>>

    /** 单本状态 */
    suspend fun statusOf(bookUrl: String): PrivateVaultStatus

    /**
     * 按"当前是否属于私密"批量校正这批书的文件位置。
     *
     * 私密 → 入柜，非私密 → 出柜。调用方传入受影响的书即可，方法内部自行判定方向，因此幂等。
     */
    suspend fun syncBooks(bookUrls: Set<String>): VaultReconcileResult

    /**
     * 分组要被删除或取消私密时，把组内书全部搬回原位置。
     *
     * **必须在该分组被删除前调用**：删分组会把 `books.group` 抹掉，之后就查不出这批书了。
     */
    suspend fun releaseGroup(groupId: Long): VaultReconcileResult

    /**
     * 启动时的一次性对账：只修复数据库状态，不主动搬文件。
     *
     * 处理"库里说在柜里但文件没了"和"文件在柜里但库里没记"两类不一致。
     */
    suspend fun reconcile(): VaultReconcileResult
}
