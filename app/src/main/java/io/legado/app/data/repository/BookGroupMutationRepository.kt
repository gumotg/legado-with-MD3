package io.legado.app.data.repository

import androidx.room.withTransaction
import io.legado.app.data.AppDatabase
import io.legado.app.data.entities.BookGroup
import io.legado.app.data.entities.TagGroupRule
import io.legado.app.domain.gateway.BookGroupMutationGateway
import io.legado.app.domain.gateway.PrivateVaultGateway
import io.legado.app.domain.model.BookGroupUpdate
import io.legado.app.domain.model.NewBookGroup
import io.legado.app.domain.model.TagGroupRuleUpdate

class BookGroupMutationRepository(
    private val database: AppDatabase,
    private val tagGroupRuleApplier: TagGroupRuleApplier,
    /**
     * 私密保险箱：分组开关变化时把组内本地书的实体文件搬进/搬出。
     *
     * 可空是为了让不关心文件搬迁的单元测试继续用两参构造——传 null 时行为与改动前一致
     * （只改数据库分组掩码，不动文件）。
     */
    private val privateVault: PrivateVaultGateway? = null,
) : BookGroupMutationGateway {

    override suspend fun addGroup(group: NewBookGroup) {
        group.pattern?.takeIf(String::isNotBlank)?.let(::Regex)

        database.withTransaction {
            val groupDao = database.bookGroupDao
            val groupId = groupDao.getUnusedId()
            val bookGroup = BookGroup(
                groupId = groupId,
                groupName = group.groupName,
                cover = group.cover,
                bookSort = group.bookSort,
                enableRefresh = group.enableRefresh,
                isPrivate = group.isPrivate,
                order = groupDao.maxOrder.plus(1),
            )

            if (groupDao.getByID(groupId) == null) {
                database.bookDao.removeGroup(groupId)
            }
            groupDao.insert(bookGroup)

            if (!group.pattern.isNullOrBlank()) {
                database.tagGroupRuleDao.insert(
                    TagGroupRule(
                        groupName = group.groupName,
                        pattern = group.pattern,
                        order = database.tagGroupRuleDao.maxOrder,
                    )
                )
                tagGroupRuleApplier.applyInCurrentTransaction()
            }
        }
    }

    override suspend fun saveGroup(
        bookGroup: BookGroupUpdate,
        ruleToSave: TagGroupRuleUpdate?,
        ruleIdToDelete: Long?,
    ) {
        ruleToSave?.pattern?.let(::Regex)

        // 关闭私密：组内容的文件必须搬回原位置。必须赶在事务之前——
        // 判定"该不该在柜里"读的是分组行，一旦先提交了 isPrivate=0，releaseGroup 仍能工作，
        // 但若事务提交后进程被杀，文件就留在柜里而没有任何 UI 能再触发搬运。
        val turningPrivateOn = bookGroup.isPrivate
        if (!turningPrivateOn) {
            privateVault?.releaseGroup(bookGroup.groupId)
        }

        database.withTransaction {
            database.bookGroupDao.update(bookGroup.toEntity())
            ruleToSave?.let { upsertTagGroupRule(it) }
            ruleIdToDelete?.let { id ->
                database.tagGroupRuleDao.getById(id)?.let { database.tagGroupRuleDao.delete(it) }
            }
            if (ruleToSave != null || ruleIdToDelete != null) {
                tagGroupRuleApplier.applyInCurrentTransaction()
            }
        }

        // 打开私密：必须在分组行提交**之后**搬文件。
        // syncBooks 内部按"书标记 ∪ 分组掩码"判定方向，分组还没写成私密时它会把方向判成"出柜"，
        // 结果就是开关打开了、文件却还在外面。
        if (turningPrivateOn) {
            val groupBookUrls = database.bookDao.bookUrlsInGroup(bookGroup.groupId).toSet()
            privateVault?.syncBooks(groupBookUrls)
        }
    }

    override suspend fun saveTagGroupRule(rule: TagGroupRuleUpdate) {
        Regex(rule.pattern)
        database.withTransaction {
            upsertTagGroupRule(rule)
            tagGroupRuleApplier.applyInCurrentTransaction()
        }
    }

    override suspend fun deleteTagGroupRule(ruleId: Long) {
        database.withTransaction {
            database.tagGroupRuleDao.getById(ruleId)?.let { database.tagGroupRuleDao.delete(it) }
            tagGroupRuleApplier.applyInCurrentTransaction()
        }
    }

    override suspend fun deleteGroup(groupId: Long) {
        // 删分组前先捞快照：removeGroup 会抹掉 books.group，之后查不出这批书，
        // 文件就会永久留在保险箱里且没有任何 UI 能再触发搬运。
        val groupIsPrivate = database.bookGroupDao.getByID(groupId)?.isPrivate == true
        if (groupIsPrivate) {
            privateVault?.releaseGroup(groupId)
        }
        database.withTransaction {
            val group = database.bookGroupDao.getByID(groupId) ?: return@withTransaction
            database.tagGroupRuleDao.getByGroupName(group.groupName)?.let {
                database.tagGroupRuleDao.delete(it)
            }
            database.bookDao.removeGroup(groupId)
            database.bookGroupDao.delete(group)
        }
    }

    private suspend fun upsertTagGroupRule(rule: TagGroupRuleUpdate) {
        val ruleDao = database.tagGroupRuleDao
        val existing = ruleDao.getByGroupName(rule.groupName)
        if (existing != null) {
            ruleDao.update(rule.toEntity(id = existing.id))
        } else {
            ruleDao.insert(rule.toEntity())
        }
    }

    private fun BookGroupUpdate.toEntity() = BookGroup(
        groupId = groupId,
        groupName = groupName,
        cover = cover,
        order = order,
        enableRefresh = enableRefresh,
        show = show,
        bookSort = bookSort,
        isPrivate = isPrivate,
    )

    private fun TagGroupRuleUpdate.toEntity(id: Long = this.id) = TagGroupRule(
        id = id,
        pattern = pattern,
        groupName = groupName,
        order = order,
    )
}
