package io.zer0.muse.workspace

import io.zer0.common.Logger
import java.io.FileOutputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

internal fun copyLocalWorkspaceDirectory(
    source: Path,
    target: Path,
    stages: LocalWorkspaceStages? = null,
    mountRoot: Path? = null,
    checkActive: () -> Unit,
) {
    val parent = target.parent?.toRealPath() ?: throw WorkspaceIoException("目标缺少上级目录")
    val sourceRoot = source.toRealPath()
    if (parent.startsWith(sourceRoot)) throw WorkspaceIoException("不能把目录复制到自身的子目录")
    val registered = stages?.begin(requireNotNull(mountRoot), parent, LocalWorkspaceStages.ContentType.DIRECTORY)
    val stage = registered?.directory ?: Files.createTempDirectory(parent, ".muse-copy-")
    try {
        val stagedRoot = Files.createDirectory(stage.resolve(LocalWorkspaceStages.CONTENT))
        Files.walkFileTree(sourceRoot, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                checkActive()
                if (stages?.isActive(dir) == true) {
                    if (dir == sourceRoot) throw WorkspaceIoException("暂存目录仍在使用，请稍后重试")
                    return FileVisitResult.SKIP_SUBTREE
                }
                if (dir.toRealPath() != dir) throw WorkspaceIoException("源目录已变化，请重新复制")
                if (dir != sourceRoot) Files.createDirectory(stagedRoot.resolve(sourceRoot.relativize(dir)))
                return FileVisitResult.CONTINUE
            }

            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                checkActive()
                val stagedFile = stagedRoot.resolve(sourceRoot.relativize(file))
                when {
                    attrs.isSymbolicLink -> copyDirectoryLink(sourceRoot, stagedRoot, file, stagedFile)
                    attrs.isRegularFile -> copyDirectoryFile(sourceRoot, file, stagedFile, checkActive)
                    else -> throw WorkspaceIoException("目录包含无法复制的文件类型：${file.fileName}")
                }
                return FileVisitResult.CONTINUE
            }
        })
        checkActive()
        // 同一存储卷内通过重命名发布，目标已存在时沿用默认的拒绝行为。
        Files.move(stagedRoot, parent.resolve(target.fileName))
    } finally {
        if (stages != null && registered != null) {
            stages.complete(registered)
        } else {
            runCatching { removeWorkspaceCopyTree(stage) }
                .onFailure { Logger.w("LocalWorkspaceFs", "无法清理未完成的目录复制：${it.javaClass.simpleName}") }
        }
    }
}

private fun copyDirectoryLink(source: Path, stage: Path, file: Path, stagedFile: Path) {
    val originalTarget = file.parent.resolve(Files.readSymbolicLink(file))
    val actualTarget = originalTarget.toRealPath()
    if (!actualTarget.startsWith(source)) {
        throw WorkspaceIoException("目录中的链接指向复制范围之外：${file.fileName}")
    }
    // 使用副本内的相对路径，移动原目录后链接仍指向这份副本。
    val copiedTarget = stage.resolve(source.relativize(actualTarget))
    val relativeTarget = stagedFile.parent.relativize(copiedTarget)
    val link = if (relativeTarget.toString().isEmpty()) stage.fileSystem.getPath(".") else relativeTarget
    Files.createSymbolicLink(stagedFile, link)
}

private fun copyDirectoryFile(source: Path, file: Path, stagedFile: Path, checkActive: () -> Unit) {
    if (!file.toRealPath().startsWith(source)) throw WorkspaceIoException("源文件已变化，请重新复制")
    Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS).use { input ->
        FileOutputStream(stagedFile.toFile()).use { output ->
            copyWorkspaceStream(input, output, Long.MAX_VALUE, checkActive)
            output.fd.sync()
        }
    }
}
