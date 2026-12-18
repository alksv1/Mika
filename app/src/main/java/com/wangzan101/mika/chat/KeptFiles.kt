package com.wangzan101.mika.chat

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import com.wangzan101.mika.cap.sandbox.FileTooLarge
import com.wangzan101.mika.cap.sandbox.SharedFile
import com.wangzan101.mika.core.agent.Turn
import com.wangzan101.mika.core.cap.sandbox.ShareRules
import com.wangzan101.mika.core.workspace.GatedFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID

/**
 * 任务交给用户的文件,放在对话里:Mika 的私有目录 files/conversation-files/<对话>/<随机>/<名字>,
 * 经 [AttachFilesProvider] 的只读地址在对话的文件卡片、侧栏「文件」和查看页里打开。
 * 不进手机的「下载」文件夹;用户点「存到手机」或明说要存时才另外导出(见 [ShareExporter])。
 * 对话删掉时整个对话的目录一起删(见 [deleteFor])。
 */
object KeptFiles {
    /** 和 attach_files.xml 里的 name 一致。 */
    private const val PATH_NAME = "kept"
    private const val DIR = "conversation-files"

    private fun root(context: Context) = File(context.filesDir, DIR)

    private fun dirOf(context: Context, conversationId: String) = dirOf(root(context), conversationId)

    private fun dirOf(root: File, conversationId: String) = File(root, safe(conversationId))

    /** 对话编号只当目录名用:去掉分隔符和点开头,不会跑到别的目录。 */
    private fun safe(id: String) = id.replace(Regex("[^A-Za-z0-9_-]"), "_").ifEmpty { "_" }

    /** 从已过关口核实的 [file](同一个句柄)复制一份进对话;返回的 [SharedFile] 没有 savedAs(没进「下载」)。 */
    suspend fun keep(context: Context, conversationId: String, file: GatedFile, requestedName: String): SharedFile = withContext(Dispatchers.IO) {
        val name = ShareRules.fitName(requestedName)
        if (file.size > ShareRules.MAX_BYTES) throw FileTooLarge(file.size)
        val dir = File(dirOf(context, conversationId), UUID.randomUUID().toString()).apply { mkdirs() }
        val target = File(dir, name)
        val digest = MessageDigest.getInstance("SHA-256")
        val coroutine = currentCoroutineContext()
        try {
            val size = file.input().use { writeBytes(it, target, digest, coroutine::ensureActive) }
            val uri = uriFor(context, target)
            SharedFile(name, size, "", uri, digest.digest().joinToString("") { "%02x".format(it) })
        } catch (e: Throwable) {
            dir.deleteRecursively()
            throw e
        }
    }

    private fun uriFor(context: Context, file: File): String =
        FileProvider.getUriForFile(context, AttachFilesProvider.authority(context.packageName), file).toString()

    private fun writeBytes(input: InputStream, target: File, digest: MessageDigest? = null, checkActive: () -> Unit = {}): Long {
        var size = 0L
        target.outputStream().use { out ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                checkActive()
                val count = input.read(buffer)
                if (count < 0) break
                size += count
                if (size > ShareRules.MAX_BYTES) throw FileTooLarge(size)
                out.write(buffer, 0, count)
                digest?.update(buffer, 0, count)
            }
        }
        return size
    }

    internal fun branchFiles(context: Context) = BranchFiles(
        root(context),
        openKept = { value ->
            val uri = Uri.parse(value)
            if (!isKept(context, uri)) null
            else context.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open kept file")
        },
        uriFor = { uriFor(context, it) },
    )

    /** 先复制选中的私有文件；历史存盘失败时只清理为这次分支新建的目录。 */
    internal class BranchFiles(
        private val root: File,
        private val openKept: (String) -> InputStream?,
        private val uriFor: (File) -> String,
    ) {
        fun copy(
            targetId: String,
            history: List<Pair<Turn, List<SharedFile>>>,
            checkActive: () -> Unit,
            save: (List<Pair<Turn, List<SharedFile>>>) -> Boolean,
        ): Boolean {
            val targetDir = dirOf(root, targetId)
            val folders = mutableListOf<File>()
            var ownsDir = false
            var saved = false
            val copies = mutableMapOf<String, String>()
            fun copiedUri(file: SharedFile): String = copies.getOrPut(file.uri) {
                checkActive()
                val input = openKept(file.uri) ?: return@getOrPut file.uri
                input.use {
                    require(ShareRules.plainName(file.name))
                    if (file.size > ShareRules.MAX_BYTES) throw FileTooLarge(file.size)
                    if (!ownsDir) {
                        Files.createDirectories(root.toPath())
                        Files.createDirectory(targetDir.toPath())
                        ownsDir = true
                    }
                    val folder = Files.createDirectory(File(targetDir, UUID.randomUUID().toString()).toPath()).toFile()
                    folders.add(folder)
                    val target = File(folder, ShareRules.fitName(file.name))
                    writeBytes(it, target, checkActive = checkActive)
                    uriFor(target)
                }
            }
            try {
                val copied = history.map { (turn, files) ->
                    turn to files.map { file ->
                        val uri = copiedUri(file)
                        if (uri == file.uri) file else file.copy(uri = uri)
                    }
                }
                checkActive()
                saved = save(copied)
                return saved
            } finally {
                if (!saved && ownsDir) {
                    folders.forEach { it.deleteRecursively() }
                    targetDir.delete()
                }
            }
        }
    }

    /** [uri] 是不是放在对话里的文件(还没存到手机)。 */
    fun isKept(context: Context, uri: Uri): Boolean =
        uri.scheme == "content" && uri.authority == AttachFilesProvider.authority(context.packageName) &&
            uri.pathSegments.firstOrNull() == PATH_NAME

    /** 删掉这个对话里放着的所有文件。 */
    fun deleteFor(context: Context, conversationId: String) {
        dirOf(context, conversationId).deleteRecursively()
    }
}
