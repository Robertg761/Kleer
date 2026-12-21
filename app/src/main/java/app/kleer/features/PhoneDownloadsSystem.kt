package app.kleer.features

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.StatFs
import java.io.File

/** The phone's transfers (the desktop build has a stand-in that downloads nothing). */
internal fun systemTransfers(context: Context): Transfers = SystemTransfers(context)

/** Android's DownloadManager into the app's own external files folder (no storage permission on Android 10+). */
internal class SystemTransfers(private val context: Context) : Transfers {
    private val manager get() = context.getSystemService(DownloadManager::class.java)
    private val folder: File? get() = context.getExternalFilesDir("downloads")

    override fun enqueue(request: TransferRequest): Long = runCatching {
        val r = DownloadManager.Request(Uri.parse(request.url))
            .setTitle(request.title)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(context, "downloads", request.fileName)
            .setAllowedOverMetered(request.mobileData)
            .setAllowedOverRoaming(false)
        if (!request.mobileData) {
            @Suppress("DEPRECATION")
            r.setAllowedNetworkTypes(DownloadManager.Request.NETWORK_WIFI)
        }
        request.description?.let(r::setDescription)
        request.headers.forEach { (k, v) -> r.addRequestHeader(k, v) }
        manager.enqueue(r)
    }.getOrDefault(-1L)

    override fun query(ids: Collection<Long>): Map<Long, TransferStatus> {
        if (ids.isEmpty()) return emptyMap()
        val out = HashMap<Long, TransferStatus>()
        runCatching {
            manager.query(DownloadManager.Query().setFilterById(*ids.toLongArray()))?.use { c ->
                val id = c.getColumnIndexOrThrow(DownloadManager.COLUMN_ID)
                val status = c.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)
                val reason = c.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)
                val so = c.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                val total = c.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                while (c.moveToNext()) {
                    val state = when (c.getInt(status)) {
                        DownloadManager.STATUS_SUCCESSFUL -> DownloadState.Done
                        DownloadManager.STATUS_FAILED -> DownloadState.Failed
                        DownloadManager.STATUS_RUNNING -> DownloadState.Downloading
                        else -> DownloadState.Queued
                    }
                    out[c.getLong(id)] = TransferStatus(state, c.getLong(so), c.getLong(total), c.getInt(reason))
                }
            }
        }
        return out
    }

    override fun remove(id: Long) { runCatching { manager.remove(id) } }
    override fun files(): Set<String> = folder?.list()?.toSet().orEmpty()
    override fun deleteFile(name: String) { folder?.let { File(it, name).delete() } }
    override fun renameFile(from: String, to: String): Boolean = folder?.let { File(it, from).renameTo(File(it, to)) } == true
    override fun freeBytes(): Long = folder?.let { runCatching { StatFs(it.path).availableBytes }.getOrNull() } ?: 0L
    override fun fileOf(name: String): File? = folder?.let { File(it, name) }
    override fun online(): Boolean = runCatching {
        val connectivity = context.getSystemService(android.net.ConnectivityManager::class.java)
        connectivity.getNetworkCapabilities(connectivity.activeNetwork)?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
    }.getOrDefault(true)
}

