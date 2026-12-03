package io.zer0.muse.workspace

import android.content.ContentResolver
import android.content.Intent
import android.net.Uri

internal const val TREE_READ = Intent.FLAG_GRANT_READ_URI_PERMISSION
internal const val TREE_WRITE = Intent.FLAG_GRANT_WRITE_URI_PERMISSION

internal interface WorkspaceTreeGrants {
    fun modes(uri: Uri): Int
    fun persist(uri: Uri, modes: Int)
    fun release(uri: Uri, modes: Int)
}

internal class AndroidWorkspaceTreeGrants(private val resolver: ContentResolver) : WorkspaceTreeGrants {
    override fun modes(uri: Uri): Int = resolver.persistedUriPermissions
        .filter { it.uri == uri }
        .fold(0) { modes, grant ->
            modes or (if (grant.isReadPermission) TREE_READ else 0) or
                (if (grant.isWritePermission) TREE_WRITE else 0)
        }

    override fun persist(uri: Uri, modes: Int) = resolver.takePersistableUriPermission(uri, modes)

    override fun release(uri: Uri, modes: Int) = resolver.releasePersistableUriPermission(uri, modes)
}
