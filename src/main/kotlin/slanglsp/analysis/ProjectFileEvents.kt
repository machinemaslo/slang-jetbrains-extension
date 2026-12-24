package slanglsp.analysis

import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.newvfs.events.VFileCopyEvent
import com.intellij.openapi.vfs.newvfs.events.VFileCreateEvent
import com.intellij.openapi.vfs.newvfs.events.VFileDeleteEvent
import com.intellij.openapi.vfs.newvfs.events.VFileEvent

/** Snapshot both names of a move, but never invalidate the original when a copy is created. */
internal fun VFileEvent.changedFile(before: Boolean): VirtualFile? = when (this) {
    is VFileCreateEvent -> if (before) null else file
    is VFileCopyEvent -> if (before) null else newParent.findChild(newChildName)
    is VFileDeleteEvent -> if (before) file else null
    else -> file
}
