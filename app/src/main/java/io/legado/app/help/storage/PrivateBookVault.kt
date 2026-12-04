package io.legado.app.help.storage

import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import io.legado.app.constant.AppLog
import io.legado.app.data.appDb
import io.legado.app.data.entities.Book
import io.legado.app.help.book.isLocal
import io.legado.app.help.book.isMarkdown
import io.legado.app.domain.model.LocalBookMetricInvalidation
import io.legado.app.utils.MD5Utils
import io.legado.app.utils.externalFiles
import io.legado.app.utils.getFile
import io.legado.app.utils.isContentScheme
import io.legado.app.utils.parseToUri
import splitties.init.appCtx
import java.io.File
import java.io.IOException

/**
 * 私密书籍的文件保险箱：把本地书的实体文件搬进应用私有目录并改名。
 *
 * ## 为什么不改 bookUrl
 *
 * `bookUrl` 是 `books` 的主键，同时被 `bookmarks`、`book_marks`、`book_character_profiles`、
 * `cast_characters`、`book_cast_memory`、`chapters` 等十余张表当外键或查询键使用。改主键意味着
 * 一次搬移要在同一个事务里重写十几张表，任何一张漏掉就是用户数据静默丢失；而 `BookDao.replace`
 * 是 delete+insert，`chapters` 对 `bookUrl` 有 CASCADE，会把整本书的目录一起删掉。
 *
 * 所以这里保持 `bookUrl` 原样（它仍然记录"这本书原本在哪"），只把**文件系统位置**另存一列
 * [Book.vaultFileUrl]。读取时由 [vaultUriOrNull] 优先返回保险箱内的路径，其余代码全都不知情。
 * 搬出时把文件写回 `bookUrl` 指向的位置，`vaultFileUrl` 清空即可——整个过程零主键变更。
 *
 * ## 目录选择
 *
 * 首选 `externalFilesDir/vault`：与用户书籍目录（通常同在 `/sdcard`）同一存储卷，
 * `renameTo` 是原子的元数据操作；且 `Android/data/<pkg>/` 在 Android 11+ 上第三方文件管理器
 * 无法浏览，相册/媒体扫描器也读不到。
 *
 * 回退 `filesDir/private_vault`：用户把书放在 SD 卡而机型有独立内部分区时，跨卷只能复制+删除，
 * 走这条分支。
 *
 * 两条路径都在 `defaultBookTreeUri` / `importBookPath` 之外，因此
 * [io.legado.app.help.book.getLocalUri] 的"失效后按文件名在书库里重新找"逻辑不会把文件搬回去。
 */
object PrivateBookVault {

    private const val VAULT_DIR_NAME = "vault"

    /** 保险箱文件名统一加这个前缀，即使在私有目录被看到也不叫原名 */
    private const val OBFUSCATED_PREFIX = "v_"

    /** 备份/恢复、清理目录时用来识别"这是我的保险箱"，不是用户书库 */
    const val VAULT_FOLDER: String = VAULT_DIR_NAME

    private val primaryRoot: File
        get() = appCtx.externalFiles.getFile(VAULT_DIR_NAME)

    private val fallbackRoot: File
        get() = appCtx.filesDir.getFile("private_" + VAULT_DIR_NAME)

    /**
     * 保险箱里的文件名：前缀 + bookUrl 的散列 + 原扩展名。
     *
     * 用 bookUrl 而不是书名生成，因为书名可以重复、可以含路径分隔符，而 bookUrl 在库里唯一。
     * 保留扩展名是为了让 txt/epub/umd/mobi/pdf 各自的解析器仍能按后缀分流（[Book.upKind]、
     * `isEpub` 等判定都只看 originName，不看物理文件名，所以改名字不影响解析）。
     */
    private fun vaultFileName(book: Book): String {
        val ext = book.originName.substringAfterLast('.', "")
            .takeIf { it.length in 1..8 && it.all(Char::isLetterOrDigit) }
        // 用完整 MD5 而不是 hashCoder：后者 32 位、且同一本书换台设备算出来的值可能不同
        // （String.hashCode 虽然稳定，但碰撞概率对上千本书并不低），碰撞会导致两本书抢同一个
        // 保险箱文件——后搬的那本会把前一本的文件顶掉。
        val digest = MD5Utils.md5Encode(book.bookUrl)
        return OBFUSCATED_PREFIX + digest + if (ext != null) ".$ext" else ""
    }

    /** 这本书此刻应该有的保险箱路径（不管文件在不在） */
    private fun vaultTarget(book: Book): File = primaryRoot.getFile(vaultFileName(book))

    /**
     * 如果这本书在保险箱里，返回其文件 URI；否则 null。
     *
     * 供 [io.legado.app.help.book.getLocalUri] 在走"原路径 → 失效重定位"之前查询。
     */
    fun vaultUriOrNull(book: Book): Uri? {
        val stored = book.vaultFileUrl
        if (stored.isNullOrBlank()) return null
        val uri = stored.parseToUri()
        if (vaultFileReadable(uri)) return uri
        // 手机换过、或用户清过 Android/data：文件真的没了，交给调用方走原有兜底
        return null
    }

    /**
     * 这本书的文件能不能整体搬走。
     *
     * 排除两类**多文件**书籍：漫画目录（一堆图片）、Markdown（正文引用同目录图片）。
     * 它们的内容分布在多个文件里，搬走主文件会断开相对引用；而目录本身没法用单个 rename 搬，
     * 硬搬的结果是阅读器一半图片读不到。这两类保持原地，UI 侧的脱敏与验证门照旧生效——
     * 它们仍然"打不开、看不见"，只是不在文件系统层面藏起来。
     */
    fun isVaultable(book: Book): Boolean {
        if (!book.isLocal) return false
        // Markdown 正文用相对路径引用同目录图片，搬走正文就断链
        if (book.isMarkdown) return false
        // 漫画书是目录（一堆图片），单个 rename 搬不走；硬搬会让一半图片读不到。
        // 目录判定必须走真实文件路径：bookUrl 是 content:// 时直接 File(路径) 永远不是目录。
        val realFile = book.bookUrl.parseToUri().let { uri ->
            if (uri.isContentScheme()) contentUriToFilePath(uri) else uri.path?.let(::File)
        }
        if (realFile != null && realFile.isDirectory) return false
        return true
    }

    /**
     * 这个 URI 现在还能不能读到内容。
     *
     * 文件系统路径用 exists 判；`content://` 只能靠真的开一次流——SAF 文档被外部删除后，
     * URI 本身仍然"合法"，只要不打开就永远不知道它已经失效。
     */
    private fun vaultFileReadable(uri: Uri): Boolean {
        if (uri.isContentScheme()) {
            return runCatching {
                appCtx.contentResolver.openInputStream(uri)?.use { true } ?: false
            }.getOrDefault(false)
        }
        val file = uri.path?.let(::File) ?: return false
        return file.isFile && file.exists()
    }

    /**
     * 把一本书的文件搬进保险箱。
     *
     * 失败时不改数据库、尽量把文件回滚到原位置，返回值告诉调用方是否可以写 `vaultFileUrl`。
     */
    suspend fun moveIn(book: Book): Result<Unit> {
        if (!isVaultable(book)) return Result.success(Unit)
        if (!book.vaultFileUrl.isNullOrBlank()) return Result.success(Unit)  // 已在柜里
        val source = book.bookUrl.parseToUri()
        val target = vaultTarget(book)
        return try {
            primaryRoot.mkdirs()
            if (target.exists()) {
                // 目标已存在有两种来路：上次搬移搬完了但写库失败（可认领），
                // 或另一本书的文件正好落在这个位置（不能认领，会串书）。
                // 判据：源文件还在，说明这次是全新的搬移请求，目标与它无关。
                if (vaultFileReadable(source)) {
                    throw IOException("保险箱目标文件已存在且源文件仍在: ${target.absolutePath}")
                }
            } else {
                moveFile(source, target)
            }
            book.vaultFileUrl = target.toString()
            LocalBookMetricInvalidation.notifyChanged(book.bookUrl)
            Result.success(Unit)
        } catch (error: Exception) {
            AppLog.put("移入私密保险箱失败: ${book.bookUrl}", error, false)
            // 搬了一半：源已空、目标有内容，说明 rename/copy 成功但后面某步失败，把文件还回去
            if (!target.exists() || target.length() == 0L) {
                target.delete()
            }
            Result.failure(error)
        }
    }

    /**
     * 把一本书的文件搬回 `bookUrl` 指向的原位置。
     *
     * 目标被别的文件占了（用户后来又在书库放了同名文件）就追加 ` (2)`，绝不覆盖——
     * 覆盖掉的那份是用户的书，且没有备份。
     */
    suspend fun moveOut(book: Book): Result<Unit> {
        val stored = book.vaultFileUrl
        if (stored.isNullOrBlank()) return Result.success(Unit)
        val source = stored.parseToUri()
        val original = book.bookUrl.parseToUri()
        return try {
            if (vaultFileReadable(source)) {
                // 优先还原成真实路径写回：与原目录同一卷时 rename 是原子操作，也不依赖
                // SAF 的写权限。还原不出来（第三方 provider / 非 primary 卷）才退回逐字节覆盖。
                val realPath = if (original.isContentScheme()) contentUriToFilePath(original) else null
                val targetFile = when {
                    realPath != null -> resolveFreeTarget(realPath)
                    original.isContentScheme() -> null
                    else -> original.path?.let(::File)
                }
                if (targetFile != null) {
                    moveFile(source, targetFile)
                } else {
                    copyBackToUri(source, original)
                }
            }
            book.vaultFileUrl = null
            LocalBookMetricInvalidation.notifyChanged(book.bookUrl)
            Result.success(Unit)
        } catch (error: Exception) {
            AppLog.put("移出私密保险箱失败: ${book.bookUrl}", error, false)
            Result.failure(error)
        }
    }

    /**
     * 搬回的目标路径。
     *
     * 文件系统路径直接算：目标不存在就用原路径，被占了（用户后来又在书库放了同名文件）就追加
     * ` (2)`——绝不覆盖，那份是用户的书且没有备份。
     *
     * 换到新路径时 `bookUrl` 与实际文件对不上，属于可接受的降级：文件回到书库（看得见、
     * 文件管理器找得到），下次打开会走 `getLocalUri` 的按文件名重定位自动接回去。
     */
    private fun resolveFreeTarget(file: File): File {
        if (!file.exists()) return file
        val parent = file.parentFile ?: return file
        val base = file.nameWithoutExtension
        val ext = file.extension.takeIf { it.isNotBlank() }
        var index = 2
        while (index < 100) {
            val candidate = File(parent, "$base ($index)" + if (ext != null) ".$ext" else "")
            if (!candidate.exists()) return candidate
            index++
        }
        return file
    }

    /**
     * 把保险箱里的文件写回一个 SAF 文档 URI（`content://`）。
     *
     * SAF 的文档没有可写的文件系统路径，只能通过 OutputStream 覆盖原文档；写不进去就抛，
     * 让调用方保留保险箱状态，别把 `vaultFileUrl` 清空造成"两处都没有"。
     */
    private fun copyBackToUri(source: Uri, target: Uri) {
        val output = appCtx.contentResolver.openOutputStream(target, "wt")
            ?: throw IOException("无法打开目标文档: $target")
        appCtx.contentResolver.openInputStream(source)?.use { input ->
            output.use { out -> input.copyTo(out) }
        } ?: run {
            output.close()
            throw IOException("无法打开源文件: $source")
        }
    }

    /**
     * 真正的字节搬运。同卷走 rename，跨卷退化为 copy+delete。
     */
    private fun moveFile(source: Uri, target: File) {
        if (!source.isContentScheme()) {
            val srcFile = source.path?.let(::File)
                ?: throw IOException("无法解析源路径: $source")
            if (!srcFile.exists()) throw IOException("源文件不存在: ${srcFile.absolutePath}")
            target.parentFile?.mkdirs()
            if (srcFile.renameTo(target)) return
            // rename 失败（跨卷）→ copy 后删源
            srcFile.copyTo(target, overwrite = true)
            if (!srcFile.delete()) {
                // 拷贝成功但删不掉源，文件会在两处各留一份；把目标删掉保持单一副本
                target.delete()
                throw IOException("源文件无法删除，已撤销: ${srcFile.absolutePath}")
            }
            return
        }
        // content:// —— SAF 选择器给的书都在这条路上，是绝大多数用户的实际情形。
        //
        // 关键：Android 11+ 上第三方应用基本**删不掉** SAF 文档（DocumentsContract.deleteDocument
        // 对用户授予的普通文档会抛 SecurityException 或静默返回 false）。原实现 copy 完就
        // runCatching 掉删除失败，结果是"保险箱里有一份、原目录也还有一份"，用户看到的正是
        // 文件没藏起来。所以这里必须先把 docs URI 还原成真实路径再走 rename/copy+delete，
        // 实在解析不出来就明确失败，让调用方回滚、别写 vaultFileUrl。
        val realPath = contentUriToFilePath(source)
        target.parentFile?.mkdirs()
        if (realPath != null) {
            if (!realPath.exists()) throw IOException("源文件不存在: ${realPath.absolutePath}")
            if (realPath.renameTo(target)) return
            realPath.copyTo(target, overwrite = true)
            if (!realPath.delete()) {
                target.delete()
                throw IOException("源文件无法删除，已撤销: ${realPath.absolutePath}")
            }
            return
        }
        // 拿不到真实路径（非 primary 存储、或第三方 provider）：拷过去，再尽力删除。
        // 删除失败必须抛，否则就是"两边各一份"的假成功。
        appCtx.contentResolver.openInputStream(source)?.use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        } ?: throw IOException("无法打开源文件: $source")
        val deleted = runCatching { DocumentsContract.deleteDocument(appCtx.contentResolver, source) }
            .getOrDefault(false)
        if (!deleted) {
            target.delete()
            throw IOException("无法删除源文档（系统限制），已撤销: $source")
        }
    }

    /**
     * 把 SAF 的 `content://` 文档 URI 还原成文件系统路径。
     *
     * 只处理 `com.android.externalstorage.documents` 这一个权威（外部存储，覆盖
     * `/sdcard`、SD 卡、以及 Android/data 下的内容）。docId 形如 `primary:Books/a.txt`，
     * 冒号前是卷标（`primary` 或 `XXXX-XXXX`），冒号后是相对路径。
     *
     * 还原不出来的返回 null，由调用方走"复制 + 尽力删除"的降级路径。
     */
    private fun contentUriToFilePath(uri: Uri): File? {
        if (!uri.isContentScheme()) return null
        if (uri.authority != "com.android.externalstorage.documents") return null
        val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: return null
        val volume = docId.substringBefore(':', "")
        val relative = docId.substringAfter(':', "")
        if (volume.isEmpty() || relative.isEmpty()) return null
        val root = when (volume) {
            "primary" -> Environment.getExternalStorageDirectory()
            "home" -> Environment.getExternalStorageDirectory()
            else -> {
                // SD 卡之类的第二卷：从 /storage 里找同名的挂载点
                val dir = File("/storage/$volume")
                if (dir.isDirectory) dir else return null
            }
        }
        return File(root, relative)
    }

    /**
     * 恢复备份后校正 `vaultFileUrl`。
     *
     * 备份里只有路径字符串，没有文件本体：同设备恢复时路径与文件名都由 bookUrl 派生，
     * 文件通常还在，保留即可；换设备恢复时路径同样成立（包名不变）但文件不存在，
     * 必须清空，否则这本书会一直卡在"保险箱里但读不到"的状态。
     */
    fun sanitizeAfterRestore(book: Book) {
        val stored = book.vaultFileUrl
        if (stored.isNullOrBlank()) return
        if (!vaultFileReadable(stored.parseToUri())) {
            book.vaultFileUrl = null
        }
    }

    /**
     * 只有 bookUrl、拿不到 Book 对象时，查一次数据库换成实际可读的路径。
     *
     * 目前只有书架排序用的 [io.legado.app.model.localBook.localBookFileSize] 走这条口子：
     * 它的函数签名是 `(bookUrl, mayBeMangaDirectory) -> Long?`，拿不到实体。
     * 其余读正文的路径都从 Book 出发，直接用 [vaultUriOrNull] 即可。
     */
    suspend fun effectiveBookUrl(bookUrl: String): String {
        val stored = appDb.bookDao.getBook(bookUrl)?.vaultFileUrl
        if (stored.isNullOrBlank()) return bookUrl
        return if (vaultFileReadable(stored.parseToUri())) stored else bookUrl
    }

    /** 保险箱里的那份文件此刻是否真的读得到 */
    fun vaultFileExists(book: Book): Boolean {
        val stored = book.vaultFileUrl ?: return false
        if (stored.isBlank()) return false
        return vaultFileReadable(stored.parseToUri())
    }
}
