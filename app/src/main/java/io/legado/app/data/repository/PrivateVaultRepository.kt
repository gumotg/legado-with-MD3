package io.legado.app.data.repository

import io.legado.app.constant.AppLog
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.Book
import io.legado.app.domain.gateway.PrivateVaultGateway
import io.legado.app.domain.model.PrivateVaultStatus
import io.legado.app.domain.model.VaultReconcileResult
import io.legado.app.help.storage.PrivateBookVault
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * 私密分组 ↔ 文件保险箱的联动。
 *
 * 判定"这本书该不该在保险箱里"的唯一依据与书架一致：单本标记 ∪ 所属私密分组。两套标准会让
 * 书架显示成私密、文件却还躺在公共目录里。
 *
 * 搬移是 IO，一律在事务外做；顺序固定为**先动文件、后写库**。反过来的话，写库成功而搬移失败
 * 会让数据库声称文件在柜里、实际还在外面——那是用户以为藏好了、其实没藏的最糟状态。先搬文件时，
 * 最坏情况是文件进了柜而 `vaultFileUrl` 没写成功，此时 [reconcile] 会确认文件丢失并清空该列，
 * 书回落到"原路径失效"，仍可由 [io.legado.app.help.book.getLocalUri] 的按文件名重定位接回。
 */
class PrivateVaultRepository(
    private val database: AppDatabase,
) : PrivateVaultGateway {

    override fun flowVaultBookUrls(): Flow<Set<String>> =
        database.bookDao.flowVaultBookUrls().map { it.toSet() }

    override suspend fun statusOf(bookUrl: String): PrivateVaultStatus = withContext(Dispatchers.IO) {
        val book = database.bookDao.getBook(bookUrl)
            ?: return@withContext PrivateVaultStatus(inVault = false, filePresent = null)
        PrivateVaultStatus(
            inVault = !book.vaultFileUrl.isNullOrBlank(),
            filePresent = if (book.vaultFileUrl.isNullOrBlank()) {
                null
            } else {
                PrivateBookVault.vaultFileExists(book)
            },
        )
    }

    /**
     * 按"当前是否属于私密"校正这批书的文件位置：私密 → 入柜，非私密 → 出柜。
     *
     * 调用方只给受影响的书，方向由方法内部判定，因此重复调用是幂等的。
     */
    override suspend fun syncBooks(bookUrls: Set<String>): VaultReconcileResult =
        withContext(Dispatchers.IO) {
            var vaulted = 0
            var restored = 0
            var restoreFailed = 0
            var vaultFailed = 0
            bookUrls.forEach { bookUrl ->
                val book = database.bookDao.getBook(bookUrl) ?: return@forEach
                // 复用保险箱自己的可搬判定：它排除了漫画目录和 Markdown 这类多文件书籍。
                // 不在这里重写一遍条件，避免两处判定日后走偏。
                if (!PrivateBookVault.isVaultable(book)) return@forEach
                val shouldHide = isPrivateNow(book)
                val inVault = !book.vaultFileUrl.isNullOrBlank()
                when {
                    shouldHide && !inVault -> {
                        if (moveInAndPersist(book)) vaulted++ else vaultFailed++
                    }

                    !shouldHide && inVault -> {
                        if (moveOutAndPersist(book)) restored++ else restoreFailed++
                    }
                }
            }
            VaultReconcileResult(
                vaulted = vaulted,
                restored = restored,
                restoreFailed = restoreFailed,
                vaultFailed = vaultFailed,
            )
        }

    /** 入柜：搬文件成功才写库；写库失败则把文件搬回去，保持"库=文件"一致。 */
    private suspend fun moveInAndPersist(book: Book): Boolean {
        val moved = PrivateBookVault.moveIn(book).isSuccess
        if (!moved) return false
        val target = book.vaultFileUrl ?: return false
        return runCatching { database.bookDao.setVaultFileUrl(book.bookUrl, target) }
            .onFailure { error ->
                AppLog.put("保险箱写入库失败，回滚文件: ${book.bookUrl}", error)
                runCatching { PrivateBookVault.moveOut(book) }
            }
            .isSuccess
    }

    /** 出柜：搬文件成功才清空列；失败则保留原状态，下次重试。 */
    private suspend fun moveOutAndPersist(book: Book): Boolean {
        if (!PrivateBookVault.moveOut(book).isSuccess) return false
        return runCatching { database.bookDao.setVaultFileUrl(book.bookUrl, null) }
            .onFailure { AppLog.put("保险箱清标记失败: ${book.bookUrl}", it) }
            .isSuccess
    }

    /**
     * 私密判定：单本标记 ∪ 所属私密分组，与书架同一口径。
     *
     * 不注入 [io.legado.app.domain.gateway.PrivateContentGateway]：这层已经在数据层，
     * 直接读 DAO 更少绕路，也避免 Repository 互相依赖。
     */
    private suspend fun isPrivateNow(book: Book): Boolean =
        book.isPrivate || database.bookDao.privateGroupsForBook(book.bookUrl) != 0L

    /**
     * 启动 / 进入私密设置时的一次性对账。
     *
     * 只修**数据库状态**，不主动搬文件：用户可能正插着 SD 卡，文件在另一台设备的备份里，
     * 擅自搬运会制造真正的丢失。真正搬移只发生在分组开关变化时。
     *
     * 修的是"库里说在柜里、文件却读不到"——清空 `vaultFileUrl`，让书回到"文件在原路径"的判定，
     * 不再一直报文件不存在。
     */
    override suspend fun reconcile(): VaultReconcileResult = withContext(Dispatchers.IO) {
        var repaired = 0
        database.bookDao.allLocalBooks().forEach { book ->
            if (!PrivateBookVault.isVaultable(book)) return@forEach
            if (book.vaultFileUrl.isNullOrBlank()) return@forEach
            if (PrivateBookVault.vaultFileExists(book)) return@forEach
            AppLog.put("保险箱文件已丢失，回退到原路径: ${book.bookUrl}")
            database.bookDao.setVaultFileUrl(book.bookUrl, null)
            repaired++
        }
        VaultReconcileResult(repaired = repaired)
    }

    /**
     * 分组被删除 / 取消私密时，把组内书全部搬回去。
     *
     * 必须在删分组**之前**调用：`removeGroup` 会抹掉 `books.group`，之后就查不出这批书。
     */
    override suspend fun releaseGroup(groupId: Long): VaultReconcileResult =
        withContext(Dispatchers.IO) {
            val bookUrls = database.bookDao.bookUrlsInGroup(groupId)
            if (bookUrls.isEmpty()) return@withContext VaultReconcileResult()
            var restored = 0
            var failed = 0
            bookUrls.forEach { bookUrl ->
                val book = database.bookDao.getBook(bookUrl) ?: return@forEach
                if (!PrivateBookVault.isVaultable(book) || book.vaultFileUrl.isNullOrBlank()) {
                    return@forEach
                }
                if (moveOutAndPersist(book)) restored++ else failed++
            }
            VaultReconcileResult(restored = restored, restoreFailed = failed)
        }
}
