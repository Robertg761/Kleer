package app.kleer.features

import android.content.Context

/** Desktop: no system download service; phone downloads never start here (the module installs them on phones only). */
internal fun systemTransfers(context: Context): Transfers = object : Transfers {
    override fun enqueue(request: TransferRequest): Long = -1
    override fun query(ids: Collection<Long>): Map<Long, TransferStatus> = emptyMap()
    override fun remove(id: Long) {}
    override fun files(): Set<String> = emptySet()
    override fun deleteFile(name: String) {}
    override fun renameFile(from: String, to: String): Boolean = false
    override fun freeBytes(): Long = 0
}
