package com.wa2c.android.cifsdocumentsprovider.data.storage.manager

import android.os.ParcelFileDescriptor
import com.wa2c.android.cifsdocumentsprovider.common.values.AccessMode
import com.wa2c.android.cifsdocumentsprovider.common.values.StorageType
import com.wa2c.android.cifsdocumentsprovider.common.values.ThumbnailType
import com.wa2c.android.cifsdocumentsprovider.data.storage.apache.ApacheFtpClient
import com.wa2c.android.cifsdocumentsprovider.data.storage.apache.ApacheSftpClient
import com.wa2c.android.cifsdocumentsprovider.data.storage.interfaces.StorageClient
import com.wa2c.android.cifsdocumentsprovider.data.storage.interfaces.StorageFile
import com.wa2c.android.cifsdocumentsprovider.data.storage.interfaces.StorageRequest
import com.wa2c.android.cifsdocumentsprovider.data.storage.jcifsng.JCifsNgClient
import com.wa2c.android.cifsdocumentsprovider.data.storage.smbj.SmbjClient
import com.wa2c.android.cifsdocumentsprovider.common.utils.logD
import com.wa2c.android.cifsdocumentsprovider.common.utils.logE
import com.wa2c.android.cifsdocumentsprovider.common.values.BUFFER_SIZE
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileOutputStream
import com.wa2c.android.cifsdocumentsprovider.common.values.ThumbnailPrefetchProgress
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Storage Client Manager
 */
@Singleton
class StorageClientManager @Inject constructor(
    private val documentFileManager: DocumentFileManager,
    private val fileDescriptorManager: FileDescriptorManager,
    private val sshKeyManager: SshKeyManager,
    private val thumbnailCacheManager: ThumbnailCacheManager,
) {

    /** jCIFS NG (SMB2,3) client */
    private val jCifsNgClient = lazy {
        JCifsNgClient(isSmb1 = false)
    }

    /** SMBJ (SMB2,3) client */
    private val smbjClient = lazy {
        SmbjClient()
    }

    /** jCIFS NG (SMB1) client */
    private val jCifsNgLegacyClient = lazy {
        JCifsNgClient(isSmb1 = true)
    }

    /** Apache FTP client */
    private val apacheFtpClient = lazy {
        ApacheFtpClient(isFtps = false)
    }

    /** Apache FTPS client */
    private val apacheFtpsClient = lazy {
        ApacheFtpClient(isFtps = true)
    }

    /** Apache SFTP client */
    private val apacheSftpClient = lazy {
        ApacheSftpClient(
            knownHostPath = sshKeyManager.knownHostPath,
            onKeyRead = documentFileManager::loadFile
        )
    }

    /** Client map */
    private val clientMap = mapOf(
        StorageType.JCIFS to jCifsNgClient,
        StorageType.SMBJ to smbjClient,
        StorageType.JCIFS_LEGACY to jCifsNgLegacyClient,
        StorageType.APACHE_FTP to apacheFtpClient,
        StorageType.APACHE_FTPS to apacheFtpsClient,
        StorageType.APACHE_SFTP to apacheSftpClient,
    )

    /**
     * Get client
     */
    private fun getClient(type: StorageType): StorageClient {
        return clientMap.getValue(type).value
    }

    /**
     * Close clients
     */
    /** Thumbnail cache size in bytes (fork addition) */
    fun getThumbnailCacheSize(): Long = thumbnailCacheManager.size()

    /** Clear thumbnail cache (fork addition) */
    fun clearThumbnailCache() = thumbnailCacheManager.clear()

    suspend fun closeClient() {
        clientMap.values.forEach {
            if (it.isInitialized()) it.value.close()
        }
        fileDescriptorManager.close()
    }

    suspend fun getFile(request: StorageRequest, ignoreCache: Boolean = false): StorageFile {
        return getClient(request.connection.storage).getFile(request, ignoreCache)
    }

    suspend fun getChildren(request: StorageRequest, ignoreCache: Boolean = false): List<StorageFile> {
        return getClient(request.connection.storage).getChildren(request, ignoreCache)
    }

    suspend fun createDirectory(request: StorageRequest): StorageFile {
        return getClient(request.connection.storage).createDirectory(request)
    }

    suspend fun createFile(request: StorageRequest): StorageFile {
        return getClient(request.connection.storage).createFile(request)
    }

    suspend fun copyFile(sourceRequest: StorageRequest, targetRequest: StorageRequest): StorageFile {
        return getClient(sourceRequest.connection.storage).copyFile(sourceRequest, targetRequest)
    }

    suspend fun renameFile(request: StorageRequest, newName: String): StorageFile {
        return getClient(request.connection.storage).renameFile(request, newName)
    }

    suspend fun moveFile(sourceRequest: StorageRequest, targetRequest: StorageRequest): StorageFile {
        return getClient(sourceRequest.connection.storage).moveFile(sourceRequest, targetRequest)
    }

    suspend fun deleteFile(request: StorageRequest): Boolean {
        return getClient(request.connection.storage).deleteFile(request)
    }

    suspend fun removeCache(request: StorageRequest): Boolean {
        return getClient(request.connection.storage).removeCache(request)
    }

    suspend fun getFileDescriptor(request: StorageRequest, mode: AccessMode, onFileRelease: suspend () -> Unit): ParcelFileDescriptor {
        return fileDescriptorManager.getFileDescriptor(
            accessMode = mode,
            callback = getClient(request.connection.storage).getProxyFileDescriptorCallback(request, mode, onFileRelease)
        )
    }

    suspend fun getThumbnailDescriptor(
        request: StorageRequest,
        onFileRelease: suspend () -> Unit
    ): ParcelFileDescriptor? {
        val type = request.thumbnailType ?: return null
        try {
            // Cached thumbnail (fork addition)
            val file = getFile(request)
            val key = thumbnailKey(request, file)
            return when (type) {
                ThumbnailType.IMAGE -> {
                    thumbnailCacheManager.getOrCreateImage(key) { temp ->
                        readToFile(request, temp)
                    }
                }
                ThumbnailType.AUDIO,
                ThumbnailType.VIDEO -> {
                    thumbnailCacheManager.getOrCreateMedia(key, type == ThumbnailType.VIDEO) {
                        getFileDescriptor(request, AccessMode.R) {}
                    }
                }
            }
        } finally {
            onFileRelease()
        }
    }

    fun cancelThumbnailLoading() {
        fileDescriptorManager.cancelThumbnailLoading()
    }

    private fun thumbnailKey(request: StorageRequest, file: StorageFile): String {
        return thumbnailCacheManager.createKey(
            connectionId = request.connection.id,
            uri = request.uri,
            size = file.size,
            lastModified = file.lastModified,
        )
    }

    /**
     * Read a remote file into a local file (fork addition).
     * Calls the client's file callback directly instead of going through a proxy
     * file descriptor, so several files can be read in parallel.
     */
    private suspend fun readToFile(request: StorageRequest, target: File) {
        val callback = getClient(request.connection.storage).getProxyFileDescriptorCallback(request, AccessMode.R) {}
        try {
            val size = callback.onGetSize()
            val buffer = ByteArray(BUFFER_SIZE)
            FileOutputStream(target).use { output ->
                var offset = 0L
                while (offset < size) {
                    currentCoroutineContext().ensureActive()
                    val length = minOf(BUFFER_SIZE.toLong(), size - offset).toInt()
                    val read = callback.onRead(offset, length, buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                    offset += read
                }
            }
        } finally {
            try { callback.onRelease() } catch (e: Exception) { logE(e) }
        }
    }

    private val _prefetchProgress = MutableStateFlow<ThumbnailPrefetchProgress?>(null)
    /** Thumbnail prefetch progress, null if not running (fork addition) */
    val prefetchProgress = _prefetchProgress.asStateFlow()

    private val prefetchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var prefetchJob: Job? = null
    private var prefetchParentUri: String? = null

    /**
     * Prefetch image thumbnails of a folder in the background (fork addition).
     * DocumentsUI requests thumbnails one by one; prefetching fills the cache in parallel.
     * @param parentUri Folder URI; a running prefetch for the same folder is kept.
     * @param targets Requests with their file info.
     * @param parallelism Number of parallel downloads (0 = disabled).
     */
    @Synchronized
    fun prefetchThumbnails(parentUri: String, targets: List<Pair<StorageRequest, StorageFile>>, parallelism: Int) {
        if (prefetchParentUri == parentUri && prefetchJob?.isActive == true) return
        cancelPrefetch()
        if (parallelism <= 0) return
        val images = targets.filter { (request, file) ->
            !file.isDirectory && request.thumbnailType == ThumbnailType.IMAGE
        }
        if (images.isEmpty()) return
        prefetchParentUri = parentUri
        val folderName = parentUri.trimEnd('/').substringAfterLast('/')
        prefetchJob = prefetchScope.launch {
            // Only files that are not cached yet (local check, no network)
            val missing = images.filter { (request, file) -> !thumbnailCacheManager.contains(thumbnailKey(request, file)) }
            logD("Thumbnail prefetch start: ${missing.size}/${images.size} files, parallelism=$parallelism, uri=$parentUri")
            if (missing.isEmpty()) return@launch
            val total = missing.size
            val done = AtomicInteger(0)
            _prefetchProgress.value = ThumbnailPrefetchProgress(folderName, 0, total)
            val queue = Channel<Pair<StorageRequest, StorageFile>>(Channel.UNLIMITED)
            missing.forEach { queue.trySend(it) }
            queue.close()
            coroutineScope {
                repeat(parallelism) {
                    launch {
                        for ((request, file) in queue) {
                            val key = thumbnailKey(request, file)
                            try {
                                thumbnailCacheManager.getOrCreateImage(key) { temp ->
                                    readToFile(request, temp)
                                }?.close()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                logE(e)
                            }
                            currentCoroutineContext().ensureActive() // no stale progress after cancel
                            _prefetchProgress.value = ThumbnailPrefetchProgress(folderName, done.incrementAndGet(), total)
                        }
                    }
                }
            }
            _prefetchProgress.value = ThumbnailPrefetchProgress(folderName, total, total, finished = true)
            logD("Thumbnail prefetch done: uri=$parentUri")
        }
    }

    /** Cancel running thumbnail prefetch (fork addition). */
    @Synchronized
    fun cancelPrefetch() {
        prefetchJob?.cancel()
        prefetchJob = null
        prefetchParentUri = null
        if (_prefetchProgress.value?.finished == false) _prefetchProgress.value = null
    }
}
