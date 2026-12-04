package com.example.frameinsert

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.TextureOverlay
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import java.io.File

class MainActivity : AppCompatActivity() {

    private var videoUri: Uri? = null
    private var imageUri: Uri? = null
    private lateinit var status: TextView
    private lateinit var processBtn: Button
    private val handler = Handler(Looper.getMainLooper())

    private val pickVideo = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) { videoUri = uri; status.text = "Video selected"; updateButton() }
    }
    private val pickImage = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) { imageUri = uri; status.text = "Image selected"; updateButton() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
        }
        val videoBtn = Button(this).apply { text = "1. Pick video" }
        val imageBtn = Button(this).apply { text = "2. Pick image" }
        processBtn = Button(this).apply { text = "3. Create video"; isEnabled = false }
        status = TextView(this).apply { text = "Pick a video and an image"; textSize = 16f; setPadding(0, 40, 0, 0) }

        layout.addView(videoBtn); layout.addView(imageBtn); layout.addView(processBtn); layout.addView(status)
        setContentView(layout)

        videoBtn.setOnClickListener {
            pickVideo.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
        }
        imageBtn.setOnClickListener {
            pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        processBtn.setOnClickListener { process() }
    }

    private fun updateButton() {
        processBtn.isEnabled = videoUri != null && imageUri != null
    }

    private fun process() {
        val video = videoUri ?: return
        val image = imageUri ?: return
        processBtn.isEnabled = false
        status.text = "Preparing..."

        // 1. Read video size (as displayed) and frame rate.
        val mmr = MediaMetadataRetriever()
        mmr.setDataSource(this, video)
        var w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 1280
        var h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 720
        val rotation = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        mmr.release()
        if (rotation == 90 || rotation == 270) { val t = w; w = h; h = t }
        val times = readVideoTimes(video)
        // The last frame starts at (lastPts - firstPts). Anything at or after this point is the last frame.
        val lastFrameStartUs = times.lastPtsUs - times.firstPtsUs - (times.frameDurationUs / 2)

        // 2. Make a full-frame version of the image (fit inside, black bars) and a transparent frame.
        val imageFrame = makeFullFrame(image, w, h)
        val emptyFrame = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) // fully transparent

        // 3. Overlay that is visible ONLY on the very last frame of the video.
        val overlay = object : BitmapOverlay() {
            override fun getBitmap(presentationTimeUs: Long): Bitmap {
                return if (presentationTimeUs >= lastFrameStartUs) imageFrame else emptyFrame
            }
        }

        val edited = EditedMediaItem.Builder(MediaItem.fromUri(video))
            .setEffects(Effects(listOf(), listOf(OverlayEffect(listOf<TextureOverlay>(overlay)))))
            .build()

        val outFile = File(cacheDir, "output.mp4")
        if (outFile.exists()) outFile.delete()

        val transformer = Transformer.Builder(this)
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    handler.removeCallbacksAndMessages(null)
                    saveToGallery(outFile)
                    status.text = "Done! Saved to Movies/FrameInsert in your gallery."
                    processBtn.isEnabled = true
                }
                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    handler.removeCallbacksAndMessages(null)
                    status.text = "Error: ${exportException.message}"
                    processBtn.isEnabled = true
                }
            })
            .build()

        transformer.start(edited, outFile.absolutePath)

        // Show progress.
        val holder = ProgressHolder()
        handler.post(object : Runnable {
            override fun run() {
                if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                    status.text = "Processing... ${holder.progress}%"
                }
                handler.postDelayed(this, 500)
            }
        })
    }

    class VideoTimes(val firstPtsUs: Long, val lastPtsUs: Long, val frameDurationUs: Long)

    // Finds the exact timestamp of the first and last video frames.
    private fun readVideoTimes(uri: Uri): VideoTimes {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(this, uri, null)
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") != true) continue

                var fps = 30.0
                if (f.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                    fps = try { f.getInteger(MediaFormat.KEY_FRAME_RATE).toDouble() }
                    catch (e: Exception) { f.getFloat(MediaFormat.KEY_FRAME_RATE).toDouble() }
                }
                val durationUs = if (f.containsKey(MediaFormat.KEY_DURATION)) f.getLong(MediaFormat.KEY_DURATION) else Long.MAX_VALUE / 2

                ex.selectTrack(i)
                ex.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                val first = maxOf(0L, ex.sampleTime)

                // Jump to the last keyframe and read every frame after it to find the last one.
                ex.seekTo(durationUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                var last = 0L
                while (ex.sampleTime >= 0) {
                    if (ex.sampleTime > last) last = ex.sampleTime
                    ex.advance()
                }
                return VideoTimes(first, last, (1_000_000 / fps).toLong())
            }
        } catch (_: Exception) {
        } finally { ex.release() }
        return VideoTimes(0, Long.MAX_VALUE / 2, 33_333)
    }

    private fun makeFullFrame(uri: Uri, w: Int, h: Int): Bitmap {
        val src = contentResolver.openInputStream(uri).use { BitmapFactory.decodeStream(it) }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.BLACK)
        val scale = minOf(w.toFloat() / src.width, h.toFloat() / src.height)
        val dw = (src.width * scale).toInt()
        val dh = (src.height * scale).toInt()
        val left = (w - dw) / 2
        val top = (h - dh) / 2
        canvas.drawBitmap(src, null, Rect(left, top, left + dw, top + dh), Paint(Paint.FILTER_BITMAP_FLAG))
        return out
    }

    private fun saveToGallery(file: File) {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "frameinsert_${System.currentTimeMillis()}.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/FrameInsert")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return
        contentResolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
        values.clear()
        values.put(MediaStore.Video.Media.IS_PENDING, 0)
        contentResolver.update(uri, values, null, null)
        file.delete()
    }
}
