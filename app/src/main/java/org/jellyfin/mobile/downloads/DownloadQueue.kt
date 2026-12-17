package org.jellyfin.mobile.downloads

import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import org.jellyfin.mobile.app.ApiClientController
import org.jellyfin.mobile.app.StorageManager
import org.jellyfin.mobile.data.dao.DownloadDao
import org.jellyfin.mobile.data.entity.DownloadFileEntity
import org.jellyfin.mobile.data.entity.DownloadFiles
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.imageApi
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.api.client.extensions.subtitleApi
import org.jellyfin.sdk.model.api.ImageFormat
import org.jellyfin.sdk.model.api.ImageType
import org.jellyfin.sdk.model.api.MediaSourceInfo
import org.jellyfin.sdk.model.api.MediaStream
import org.jellyfin.sdk.model.api.MediaStreamType
import timber.log.Timber
import java.io.IOException

class DownloadQueue(
    private val context: Context,
    private val apiClientController: ApiClientController,
    private val downloadDao: DownloadDao,
    private val downloadNotificationManager: DownloadNotificationManager,
    private val storageManager: StorageManager,
    okHttpClient: OkHttpClient,
) {
    private data class QueuedFile(val file: DownloadFileEntity, val remoteUri: Uri)

    private data class SubtitleMetadata(
        val index: Int,
        val language: String?,
        val codec: String?,
        val displayTitle: String?,
    )

    private val _downloader = FileDownloader(okHttpClient)
    private val _downloads = mutableListOf<DownloadFiles>()

    suspend fun prepare(): Boolean {
        val queuedDownloads = downloadDao.getQueuedDownloads()
        _downloads.clear()
        _downloads.addAll(queuedDownloads)
        return _downloads.any()
    }

    suspend fun process() {
        while (_downloads.any()) {
            val iterator = _downloads.iterator()
            while (iterator.hasNext()) {
                val downloadWithFiles = iterator.next()
                process(downloadWithFiles)
                iterator.remove()
            }

            // Refetch the queued downloads
            prepare()
        }
    }

    private suspend fun process(downloadWithFiles: DownloadFiles) {
        // Mark as downloading
        downloadDao.update(downloadWithFiles.download.copy(status = DownloadStatus.DOWNLOADING))
        val api = apiClientController.getApiClient(downloadWithFiles.download.serverId, downloadWithFiles.download.userId)

        try {
            val queuedFiles = prepareFiles(api, downloadWithFiles)

            val notificationProgressCallback = downloadNotificationManager.downloadFile(
                downloadWithFiles.download.id,
                downloadWithFiles.download.getDisplayName(context).orEmpty(),
            )

            for (queuedFile in queuedFiles) {
                if (queuedFile.file.type == DownloadFileType.SUBTITLE) {
                    downloadSubtitle(api, queuedFile, notificationProgressCallback)
                } else {
                    download(api, queuedFile, notificationProgressCallback)
                }
            }

            notificationProgressCallback.onEnd()
            downloadDao.update(downloadWithFiles.download.copy(status = DownloadStatus.DOWNLOADED))
        } catch (e: CancellationException) {
            // The download could've been canceled by the app, in which case we need to refresh it before making changes
            val download = downloadDao.getDownload(downloadWithFiles.download.id)
            if (download?.status == DownloadStatus.DOWNLOADING) {
                downloadDao.update(download.copy(status = DownloadStatus.QUEUED))
            }
            throw e
        } catch (e: IOException) {
            downloadDao.update(downloadWithFiles.download.copy(status = DownloadStatus.QUEUED))
            throw e
        } catch (e: Exception) {
            downloadDao.update(downloadWithFiles.download.copy(status = DownloadStatus.ERROR))
            throw e
        }
    }

    private suspend fun download(
        api: ApiClient,
        queuedFile: QueuedFile,
        progressCallback: FileDownloader.ProgressCallback,
    ) {
        val (file, remoteUri) = queuedFile

        // Verify downloaded files and skip if valid
        if (file.status == DownloadStatus.DOWNLOADED && file.size > 0) {
            val documentFile = DocumentFile.fromSingleUri(context, file.uri)
            if (documentFile?.exists() == true && documentFile.length() == file.size) return
        }

        val fileDescriptor = context.contentResolver.openFileDescriptor(file.uri, "rw")
            ?: error("Unable to open file descriptor for ${file.fileName}")

        downloadDao.updateFile(file.copy(status = DownloadStatus.DOWNLOADING))

        try {
            _downloader.downloadAndSave(
                api = api,
                from = remoteUri,
                to = fileDescriptor,
                progressCallback = progressCallback,
            )

            // Update file record with final size and status
            downloadDao.updateFile(
                file.copy(
                    size = DocumentFile.fromSingleUri(context, file.uri)?.length() ?: 0L,
                    status = DownloadStatus.DOWNLOADED,
                ),
            )
        } catch (e: IOException) {
            downloadDao.updateFile(file.copy(status = DownloadStatus.QUEUED))
            throw e
        } catch (e: Exception) {
            downloadDao.updateFile(file.copy(status = DownloadStatus.ERROR))
            throw e
        }
    }

    /**
     * Downloads an external subtitle file. Subtitles are optional for playback, so a failed download should never
     * prevent the main item from being downloaded. The failed file is removed instead so it can be retried later.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun downloadSubtitle(
        api: ApiClient,
        queuedFile: QueuedFile,
        progressCallback: FileDownloader.ProgressCallback,
    ) {
        try {
            download(api, queuedFile, progressCallback)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.w(e, "Failed to download subtitle ${queuedFile.file.fileName}, skipping")
            DocumentFile.fromSingleUri(context, queuedFile.file.uri)?.delete()
            downloadDao.deleteFile(queuedFile.file.id)
        }
    }

    private suspend fun prepareFiles(api: ApiClient, downloadWithFiles: DownloadFiles): List<QueuedFile> {
        val storageLocation = storageManager.getStorageLocation()
        val itemLocation = storageLocation?.findFile(downloadWithFiles.download.path)
            ?: storageLocation?.createDirectory(downloadWithFiles.download.path)
            ?: error("Unable to find or create folder ${downloadWithFiles.download.path}")

        return buildList {
            // Add image as first item so it can be shown in UI during downloads
            preparePrimaryImageFile(api, downloadWithFiles, itemLocation)?.let(::add)

            // Add main item second as it is (often) the largest and important file
            prepareMainFile(api, downloadWithFiles, itemLocation).let(::add)

            // Add external subtitles after the main item
            prepareSubtitleFiles(api, downloadWithFiles, itemLocation).forEach(::add)
        }
    }

    private suspend fun prepareMainFile(
        api: ApiClient,
        downloadWithFiles: DownloadFiles,
        itemLocation: DocumentFile,
    ) = QueuedFile(
        file = createOrUpdateFile(
            filter = { it.type == DownloadFileType.ITEM },
            downloadWithFiles = downloadWithFiles,
            itemLocation = itemLocation,
            type = DownloadFileType.ITEM,
            fileName = downloadWithFiles.download.item.path?.replace(Regex("^.*[\\\\/]"), "") ?: error("Missing item path"),
        ),
        remoteUri = api.libraryApi.getDownloadUrl(downloadWithFiles.download.item.id).toUri()
    )

    private suspend fun preparePrimaryImageFile(
        api: ApiClient,
        downloadWithFiles: DownloadFiles,
        itemLocation: DocumentFile
    ): QueuedFile? = downloadWithFiles.download.item.imageTags?.get(ImageType.PRIMARY)?.let { imageTag ->
        QueuedFile(
            file = createOrUpdateFile(
                filter = { it.type == DownloadFileType.IMAGE_PRIMARY },
                downloadWithFiles = downloadWithFiles,
                itemLocation = itemLocation,
                type = DownloadFileType.IMAGE_PRIMARY,
                fileName = "primary.webp",
            ),
            remoteUri = api.imageApi.getItemImageUrl(
                itemId = downloadWithFiles.download.item.id,
                imageType = ImageType.PRIMARY,
                tag = imageTag,
                format = ImageFormat.WEBP,
            ).toUri()
        )
    }

    private suspend fun prepareSubtitleFiles(
        api: ApiClient,
        downloadWithFiles: DownloadFiles,
        itemLocation: DocumentFile,
    ): List<QueuedFile> {
        val mediaSource = downloadWithFiles.download.item.mediaSources?.firstOrNull() ?: return emptyList()
        val queuedFiles = mutableListOf<QueuedFile>()

        for (stream in mediaSource.mediaStreams.orEmpty()) {
            if (stream.type == MediaStreamType.SUBTITLE && stream.isExternal) {
                prepareSubtitleFile(api, downloadWithFiles, mediaSource, stream, itemLocation)
                    ?.let(queuedFiles::add)
            }
        }

        return queuedFiles
    }

    private suspend fun prepareSubtitleFile(
        api: ApiClient,
        downloadWithFiles: DownloadFiles,
        mediaSource: MediaSourceInfo,
        stream: MediaStream,
        itemLocation: DocumentFile,
    ): QueuedFile? {
        val extension = getSubtitleExtension(stream.codec) ?: return null
        val remoteUri = getSubtitleUri(api, downloadWithFiles, mediaSource, stream, extension) ?: return null
        val fileName = getSubtitleFileName(downloadWithFiles.download.item.path, stream, extension)

        return QueuedFile(
            file = createOrUpdateFile(
                filter = { it.type == DownloadFileType.SUBTITLE && it.subtitleIndex == stream.index },
                downloadWithFiles = downloadWithFiles,
                itemLocation = itemLocation,
                type = DownloadFileType.SUBTITLE,
                fileName = fileName,
                subtitle = SubtitleMetadata(
                    index = stream.index,
                    language = stream.language,
                    codec = stream.codec,
                    displayTitle = stream.displayTitle,
                ),
            ),
            remoteUri = remoteUri,
        )
    }

    private fun getSubtitleUri(
        api: ApiClient,
        downloadWithFiles: DownloadFiles,
        mediaSource: MediaSourceInfo,
        stream: MediaStream,
        extension: String,
    ): Uri? {
        stream.deliveryUrl?.takeIf { it.isNotBlank() }?.let { deliveryUrl ->
            return if (deliveryUrl.startsWith("http://") || deliveryUrl.startsWith("https://")) {
                Uri.parse(deliveryUrl)
            } else {
                api.createUrl(deliveryUrl).toUri()
            }
        }

        val mediaSourceId = mediaSource.id?.takeIf { it.isNotBlank() } ?: return null
        return api.subtitleApi.getSubtitleUrl(
            routeItemId = downloadWithFiles.download.item.id,
            routeMediaSourceId = mediaSourceId,
            routeIndex = stream.index,
            routeFormat = extension,
        ).toUri()
    }

    private fun getSubtitleFileName(
        itemPath: String?,
        stream: MediaStream,
        extension: String,
    ): String {
        val baseName = itemPath
            ?.replace(Regex("^.*[\\\\/]"), "")
            ?.substringBeforeLast('.')
            ?.takeIf { it.isNotBlank() }
            ?: "subtitle"
        val language = stream.language
            ?.replace(Regex("[^A-Za-z0-9_-]"), "")
            ?.takeIf { it.isNotBlank() }
            ?: "und"

        return "$baseName.$language.${stream.index}.$extension"
    }

    private fun getSubtitleExtension(codec: String?): String? = when (codec?.lowercase()) {
        "srt", "subrip" -> "srt"
        "ass", "ssa" -> "ass"
        "vtt", "webvtt" -> "vtt"
        "ttml" -> "ttml"
        "sub", "idx" -> "sub"
        "pgs", "pgssub" -> "sup"
        else -> null
    }

    @Suppress("LongParameterList")
    private suspend fun createOrUpdateFile(
        filter: (DownloadFileEntity) -> Boolean,
        downloadWithFiles: DownloadFiles,
        itemLocation: DocumentFile,
        type: DownloadFileType,
        fileName: String,
        subtitle: SubtitleMetadata? = null,
    ): DownloadFileEntity {
        var downloadFile = downloadWithFiles.files.firstOrNull(filter)

        val file = itemLocation.findFile(fileName)
            ?: itemLocation.createFile("", fileName)
            ?: error("Unable to create file $fileName")

        if (downloadFile != null) {
            downloadFile = downloadFile.copy(
                type = type,
                size = 0L,
                fileName = fileName,
                uri = file.uri,
                status = DownloadStatus.QUEUED,
                subtitleIndex = subtitle?.index,
                subtitleLanguage = subtitle?.language,
                subtitleCodec = subtitle?.codec,
                subtitleDisplayTitle = subtitle?.displayTitle,
            )
            downloadDao.updateFile(downloadFile)
            return downloadFile
        } else {
            downloadFile = DownloadFileEntity(
                downloadId = downloadWithFiles.download.id,
                type = type,
                size = 0L,
                fileName = fileName,
                uri = file.uri,
                status = DownloadStatus.QUEUED,
                subtitleIndex = subtitle?.index,
                subtitleLanguage = subtitle?.language,
                subtitleCodec = subtitle?.codec,
                subtitleDisplayTitle = subtitle?.displayTitle,
            )

            val id = downloadDao.insertFile(downloadFile)
            downloadFile = downloadFile.copy(id = id)
            return downloadFile
        }
    }
}
