package com.margelo.nitro.com.mediatoolkit

import android.content.Context
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Clock
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSourceBitmapLoader
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultAssetLoaderFactory
import androidx.media3.transformer.DefaultDecoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch

/**
 * Audio trim using Jetpack Media3 Transformer.
 * Output is an M4A (MP4 container, AAC codec). Source can be any format Media3
 * can decode (mp3, m4a, wav, aac, ogg, flac, ...).
 * Blocks the calling thread — invoke from a background thread/coroutine.
 */
@UnstableApi
internal object AudioProcessor {

  fun trimAudio(
    context: Context,
    uri: String,
    startMs: Long,
    endMs: Long,
    outputPath: String?,
    onProgress: (Int) -> Unit
  ): Map<String, Any> {
    val out = outputPath ?: tempPath()
    val outFile = File(out)
    outFile.parentFile?.mkdirs()
    if (outFile.exists()) outFile.delete()

    val clippingConfig = MediaItem.ClippingConfiguration.Builder()
      .setStartPositionMs(startMs)
      .setEndPositionMs(endMs)
      .build()

    val mediaItem = MediaItem.Builder()
      .setUri(toAndroidUri(uri))
      .setClippingConfiguration(clippingConfig)
      .build()

    // Strip any video track so output is audio-only.
    val editedItem = EditedMediaItem.Builder(mediaItem)
      .setRemoveVideo(true)
      .setEffects(Effects.EMPTY)
      .build()

    val latch = CountDownLatch(1)
    var exportError: Exception? = null

    // The default asset loader, but seeking local VBR MP3s exactly: by their
    // Xing table of contents a cut would start seconds from startMs
    val assetLoaderFactory = DefaultAssetLoaderFactory(
      context,
      DefaultDecoderFactory.Builder(context).build(),
      Clock.DEFAULT,
      DefaultMediaSourceFactory(context, ExactMp3Seeking.wrap(DefaultExtractorsFactory())),
      DataSourceBitmapLoader(context)
    )

    val transformer = Transformer.Builder(context)
      .setAssetLoaderFactory(assetLoaderFactory)
      .setAudioMimeType(MimeTypes.AUDIO_AAC)
      .addListener(object : Transformer.Listener {
        override fun onCompleted(composition: Composition, result: ExportResult) {
          latch.countDown()
        }
        override fun onError(composition: Composition, result: ExportResult, exception: ExportException) {
          exportError = exception
          latch.countDown()
        }
      })
      .build()

    val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    mainHandler.post {
      try {
        transformer.start(editedItem, out)
      } catch (e: Exception) {
        exportError = e
        latch.countDown()
      }
    }

    latch.await()

    exportError?.let { throw MediaToolkitException.ProcessingFailed("Audio trim failed: ${it.message}") }

    onProgress(100)
    return buildAudioResult(out)
  }

  // ─── Helpers ─────────────────────────────────────────────────────────────

  private fun toAndroidUri(uri: String): Uri =
    if (uri.startsWith("file://") || uri.startsWith("content://")) Uri.parse(uri)
    else Uri.fromFile(File(uri))

  private fun tempPath(): String {
    val dir = System.getProperty("java.io.tmpdir") ?: "/data/local/tmp"
    File(dir).mkdirs()
    return "$dir/${UUID.randomUUID()}.m4a"
  }

  private fun buildAudioResult(path: String): Map<String, Any> {
    val file = File(path)
    val size = file.length()
    val retriever = android.media.MediaMetadataRetriever()
    var duration = 0L
    try {
      retriever.setDataSource(path)
      duration = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
        ?.toLongOrNull() ?: 0L
    } catch (_: Exception) {
    } finally {
      retriever.release()
    }
    return mapOf(
      "uri"      to "file://$path",
      "size"     to size,
      "width"    to 0,
      "height"   to 0,
      "duration" to duration,
      "mime"     to "audio/mp4"
    )
  }
}
