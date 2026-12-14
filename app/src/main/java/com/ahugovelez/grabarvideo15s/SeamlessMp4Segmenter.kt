package com.ahugovelez.grabarvideo15s

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SeamlessMp4Segmenter(
    private val outputDir: File,
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val videoBitrate: Int,
    private val onSegmentCompleted: (File) -> Unit,
    private val onStatsUpdated: (segmentsCount: Int, currentFileName: String) -> Unit
) {
    companion object {
        private const val SEGMENT_DURATION_US = 15_000_000L // 15 segundos
        private const val MAX_SEGMENT_BYTES = 5L * 1024L * 1024L // 5 MB objetivo por segmento de 15s
        private const val AUDIO_SAMPLE_RATE = 44100
        private const val AUDIO_BITRATE = 64000
    }

    private val safeFps = fps.coerceIn(5, 30)
    private val frameIntervalUs = 1_000_000L / safeFps

    private val isRunning = AtomicBoolean(false)
    private var videoEncoder: MediaCodec? = null
    private var audioEncoder: MediaCodec? = null
    private var audioRecord: AudioRecord? = null

    private var muxer: MediaMuxer? = null
    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var muxerStarted = false

    private var videoFormatOutput: MediaFormat? = null
    private var audioFormatOutput: MediaFormat? = null

    private var currentFile: File? = null
    private var segmentStartPtsUs = -1L
    private var baseNanoTime = 0L
    private var approxBytesWritten = 0L
    private val completedSegments = AtomicInteger(0)

    private val muxerLock = Object()
    private val frameQueueLock = Object()
    private var audioThread: Thread? = null
    private var encoderThread: Thread? = null

    private val encoderInputYuv = ByteArray(width * height * 3 / 2)
    private val pendingYuv420 = ByteArray(width * height * 3 / 2)
    private var hasPendingFrame = false

    private val latestJpegLock = Object()
    private var latestJpeg: ByteArray? = null
    private var lastJpegEncodeMs = 0L
    private val jpegRect = Rect(0, 0, width, height)
    private val jpegStream = ByteArrayOutputStream(65536)

    private val fileNameFormatter = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
    private var colorFormat = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar

    fun start() {
        if (isRunning.getAndSet(true)) return
        if (!outputDir.exists()) outputDir.mkdirs()

        baseNanoTime = System.nanoTime()
        setupVideoEncoder()
        setupAudioEncoder()
        startAudioCaptureThread()
        startVideoEncoderThread()
    }

    fun stop() {
        if (!isRunning.getAndSet(false)) return
        synchronized(frameQueueLock) {
            frameQueueLock.notifyAll()
        }
        try {
            encoderThread?.join(1200)
        } catch (_: Exception) {
        }
        try {
            audioThread?.join(1000)
        } catch (_: Exception) {
        }
        synchronized(muxerLock) {
            closeCurrentMuxerLocked()
            try {
                videoEncoder?.stop()
                videoEncoder?.release()
            } catch (_: Exception) {
            }
            videoEncoder = null

            try {
                audioEncoder?.stop()
                audioEncoder?.release()
            } catch (_: Exception) {
            }
            audioEncoder = null

            try {
                audioRecord?.stop()
                audioRecord?.release()
            } catch (_: Exception) {
            }
            audioRecord = null
        }
    }

    fun getLatestJpegBytes(): ByteArray? {
        synchronized(latestJpegLock) {
            return latestJpeg
        }
    }

    private fun setupVideoEncoder() {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, videoBitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, safeFps)
            setFloat(MediaFormat.KEY_CAPTURE_RATE, safeFps.toFloat())
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            )
            setInteger(
                MediaFormat.KEY_BITRATE_MODE,
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            )
        }

        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val caps = codec.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
        colorFormat = when {
            caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar) ->
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
            caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar) ->
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
            else -> MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
        }
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat)

        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        videoEncoder = codec
    }

    private fun setupAudioEncoder() {
        try {
            val format = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                AUDIO_SAMPLE_RATE,
                1
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            audioEncoder = codec
        } catch (_: Exception) {
            audioEncoder = null
        }
    }

    private fun startAudioCaptureThread() {
        val encoder = audioEncoder ?: return
        val minBuf = AudioRecord.getMinBufferSize(
            AUDIO_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) return

        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.CAMCORDER,
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
        } catch (_: Exception) {
            null
        } ?: return

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            return
        }

        audioRecord = record
        record.startRecording()

        audioThread = Thread({
            val pcmBuf = ByteArray(2048)
            val bufferInfo = MediaCodec.BufferInfo()

            while (isRunning.get()) {
                val read = record.read(pcmBuf, 0, pcmBuf.size)
                if (read > 0) {
                    val ptsUs = (System.nanoTime() - baseNanoTime) / 1000L
                    try {
                        val inIdx = encoder.dequeueInputBuffer(5000)
                        if (inIdx >= 0) {
                            val inBuf = encoder.getInputBuffer(inIdx)
                            inBuf?.clear()
                            inBuf?.put(pcmBuf, 0, read)
                            encoder.queueInputBuffer(inIdx, 0, read, ptsUs, 0)
                        }
                        drainEncoder(encoder, bufferInfo, isVideo = false)
                    } catch (_: Exception) {
                    }
                }
            }
        }, "AudioCaptureThread").apply { start() }
    }

    fun submitNv21Frame(nv21: ByteArray, srcWidth: Int, srcHeight: Int) {
        if (!isRunning.get()) return
        synchronized(frameQueueLock) {
            val frameSize = width * height
            val copyY = minOf(frameSize, nv21.size)
            System.arraycopy(nv21, 0, pendingYuv420, 0, copyY)

            var uPos = frameSize
            var vPos = frameSize + (frameSize / 4)
            var uvIdx = srcWidth * srcHeight
            val limit = minOf(nv21.size - 1, uvIdx + (frameSize / 2))
            while (uvIdx + 1 < limit) {
                val vByte = nv21[uvIdx]
                val uByte = nv21[uvIdx + 1]
                if (uPos < frameSize + (frameSize / 4)) {
                    pendingYuv420[uPos++] = uByte
                }
                if (vPos < pendingYuv420.size) {
                    pendingYuv420[vPos++] = vByte
                }
                uvIdx += 2
            }
            hasPendingFrame = true
            frameQueueLock.notify()
        }
    }

    fun submitYuv420Image(image: Image) {
        if (!isRunning.get()) return
        try {
            val w = image.width
            val h = image.height
            val yPlane = image.planes[0]
            val uPlane = image.planes[1]
            val vPlane = image.planes[2]

            synchronized(frameQueueLock) {
                copyPlaneToPacked(
                    yPlane.buffer, yPlane.rowStride, yPlane.pixelStride,
                    w, h, pendingYuv420, 0
                )
                val uvW = w / 2
                val uvH = h / 2
                val uOffset = w * h
                val vOffset = uOffset + (uvW * uvH)

                copyPlaneToPacked(
                    uPlane.buffer, uPlane.rowStride, uPlane.pixelStride,
                    uvW, uvH, pendingYuv420, uOffset
                )
                copyPlaneToPacked(
                    vPlane.buffer, vPlane.rowStride, vPlane.pixelStride,
                    uvW, uvH, pendingYuv420, vOffset
                )
                hasPendingFrame = true
                frameQueueLock.notify()
            }
        } catch (_: Exception) {
        }
    }

    private fun copyPlaneToPacked(
        buf: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        planeW: Int,
        planeH: Int,
        dst: ByteArray,
        dstOffset: Int
    ) {
        var outPos = dstOffset
        if (pixelStride == 1 && rowStride == planeW) {
            val total = planeW * planeH
            val oldPos = buf.position()
            buf.position(0)
            val toRead = minOf(total, buf.remaining(), dst.size - outPos)
            if (toRead > 0) {
                buf.get(dst, outPos, toRead)
            }
            buf.position(oldPos)
            return
        }

        for (r in 0 until planeH) {
            val rowStart = r * rowStride
            for (c in 0 until planeW) {
                val idx = rowStart + c * pixelStride
                if (idx >= 0 && idx < buf.limit() && outPos < dst.size) {
                    dst[outPos++] = buf.get(idx)
                }
            }
        }
    }

    private fun startVideoEncoderThread() {
        val localWorkYuv = ByteArray(width * height * 3 / 2)
        val nv21ForJpeg = ByteArray(width * height * 3 / 2)

        encoderThread = Thread({
            var nextEncodedPtsUs = 0L
            var hasEncodedFirstFrame = false

            while (isRunning.get()) {
                var gotFrame = false
                synchronized(frameQueueLock) {
                    while (isRunning.get() && !hasPendingFrame) {
                        try {
                            frameQueueLock.wait(100)
                        } catch (_: InterruptedException) {
                        }
                    }
                    if (isRunning.get() && hasPendingFrame) {
                        System.arraycopy(pendingYuv420, 0, localWorkYuv, 0, localWorkYuv.size)
                        hasPendingFrame = false
                        gotFrame = true
                    }
                }

                if (!gotFrame || !isRunning.get()) continue

                // Actualizar JPEG para el servidor HTTP cada ~150 ms usando YuvImage directo
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastJpegEncodeMs >= 150L) {
                    lastJpegEncodeMs = nowMs
                    packI420ToNv21(localWorkYuv, nv21ForJpeg, width, height)
                    jpegStream.reset()
                    val yuvImg = YuvImage(nv21ForJpeg, ImageFormat.NV21, width, height, null)
                    if (yuvImg.compressToJpeg(jpegRect, 70, jpegStream)) {
                        val bytes = jpegStream.toByteArray()
                        synchronized(latestJpegLock) {
                            latestJpeg = bytes
                        }
                    }
                }

                // Cadencia real de FPS: descartar cuadros excedentes para lograr FPS estables (ej. 15 FPS)
                val nowPtsUs = (System.nanoTime() - baseNanoTime) / 1000L
                if (hasEncodedFirstFrame && nowPtsUs < nextEncodedPtsUs) {
                    continue
                }

                packI420ToEncoderYuv(localWorkYuv, encoderInputYuv, width, height, colorFormat)

                val encoder = videoEncoder
                if (isRunning.get() && encoder != null) {
                    val ptsToUse = if (!hasEncodedFirstFrame) {
                        hasEncodedFirstFrame = true
                        nextEncodedPtsUs = nowPtsUs + frameIntervalUs
                        nowPtsUs
                    } else {
                        // Alinear al intervalo exacto para FPS constantes y limpios en FFmpeg/Windows
                        while (nextEncodedPtsUs + frameIntervalUs <= nowPtsUs) {
                            nextEncodedPtsUs += frameIntervalUs
                        }
                        val assigned = nextEncodedPtsUs
                        nextEncodedPtsUs += frameIntervalUs
                        assigned
                    }

                    try {
                        val inIdx = encoder.dequeueInputBuffer(5000)
                        if (inIdx >= 0) {
                            val inBuf = encoder.getInputBuffer(inIdx)
                            inBuf?.clear()
                            inBuf?.put(encoderInputYuv)
                            encoder.queueInputBuffer(inIdx, 0, encoderInputYuv.size, ptsToUse, 0)
                        }
                        val bufferInfo = MediaCodec.BufferInfo()
                        drainEncoder(encoder, bufferInfo, isVideo = true)
                    } catch (_: Exception) {
                    }
                }
            }
        }, "VideoEncoderThread").apply { start() }
    }

    private fun packI420ToEncoderYuv(
        i420: ByteArray,
        dst: ByteArray,
        w: Int,
        h: Int,
        targetColorFormat: Int
    ) {
        val frameSize = w * h
        val uvCount = frameSize / 4
        val uStart = frameSize
        val vStart = frameSize + uvCount

        System.arraycopy(i420, 0, dst, 0, frameSize)

        val isSemiPlanar = targetColorFormat == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
        if (!isSemiPlanar) {
            val copyLen = minOf(uvCount * 2, i420.size - frameSize, dst.size - frameSize)
            if (copyLen > 0) {
                System.arraycopy(i420, frameSize, dst, frameSize, copyLen)
            }
            return
        }

        var outUv = frameSize
        for (idx in 0 until uvCount) {
            if (outUv + 1 >= dst.size) break
            dst[outUv++] = i420[uStart + idx]
            dst[outUv++] = i420[vStart + idx]
        }
    }

    private fun packI420ToNv21(i420: ByteArray, nv21: ByteArray, w: Int, h: Int) {
        val frameSize = w * h
        val uvCount = frameSize / 4
        val uStart = frameSize
        val vStart = frameSize + uvCount

        System.arraycopy(i420, 0, nv21, 0, frameSize)
        var outUv = frameSize
        for (idx in 0 until uvCount) {
            if (outUv + 1 >= nv21.size) break
            nv21[outUv++] = i420[vStart + idx]
            nv21[outUv++] = i420[uStart + idx]
        }
    }

    private fun drainEncoder(
        encoder: MediaCodec,
        bufferInfo: MediaCodec.BufferInfo,
        isVideo: Boolean
    ) {
        while (true) {
            val outIdx = encoder.dequeueOutputBuffer(bufferInfo, 0)
            if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                break
            } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized(muxerLock) {
                    if (isVideo) {
                        videoFormatOutput = encoder.outputFormat
                    } else {
                        audioFormatOutput = encoder.outputFormat
                    }
                    tryStartMuxerLocked()
                }
            } else if (outIdx >= 0) {
                val encodedData = encoder.getOutputBuffer(outIdx)
                if (encodedData != null && (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && bufferInfo.size > 0) {
                    synchronized(muxerLock) {
                        val isKeyFrame = isVideo && ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0)

                        if (muxerStarted && isVideo && isKeyFrame) {
                            val elapsedUs = bufferInfo.presentationTimeUs - segmentStartPtsUs
                            if (elapsedUs >= SEGMENT_DURATION_US || approxBytesWritten >= MAX_SEGMENT_BYTES) {
                                rotateSegmentLocked(bufferInfo.presentationTimeUs)
                            }
                        }

                        if (!muxerStarted) {
                            tryStartMuxerLocked(bufferInfo.presentationTimeUs)
                        }

                        if (muxerStarted && muxer != null) {
                            val trackIdx = if (isVideo) videoTrackIndex else audioTrackIndex
                            if (trackIdx >= 0) {
                                encodedData.position(bufferInfo.offset)
                                encodedData.limit(bufferInfo.offset + bufferInfo.size)
                                muxer?.writeSampleData(trackIdx, encodedData, bufferInfo)
                                approxBytesWritten += bufferInfo.size
                            }
                        }
                    }
                }
                encoder.releaseOutputBuffer(outIdx, false)
            }
        }
    }

    private fun tryStartMuxerLocked(initialPtsUs: Long = -1L) {
        if (muxerStarted) return
        val vFmt = videoFormatOutput ?: return
        val aFmt = audioFormatOutput

        val fileName = "VID_${fileNameFormatter.format(Date())}.mp4"
        val file = File(outputDir, fileName)
        currentFile = file

        val newMuxer = MediaMuxer(file.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        videoTrackIndex = newMuxer.addTrack(vFmt)
        audioTrackIndex = if (aFmt != null) newMuxer.addTrack(aFmt) else -1
        newMuxer.start()

        muxer = newMuxer
        muxerStarted = true
        approxBytesWritten = 0L
        segmentStartPtsUs = if (initialPtsUs >= 0L) initialPtsUs else (System.nanoTime() - baseNanoTime) / 1000L
        onStatsUpdated(completedSegments.get(), file.name)
    }

    private fun rotateSegmentLocked(newPtsUs: Long) {
        closeCurrentMuxerLocked()
        tryStartMuxerLocked(newPtsUs)
    }

    private fun closeCurrentMuxerLocked() {
        val finishedFile = currentFile
        if (muxerStarted && muxer != null) {
            try {
                muxer?.stop()
                muxer?.release()
            } catch (_: Exception) {
            }
        }
        muxer = null
        muxerStarted = false
        videoTrackIndex = -1
        audioTrackIndex = -1
        currentFile = null

        if (finishedFile != null && finishedFile.exists() && finishedFile.length() > 1024L) {
            val count = completedSegments.incrementAndGet()
            onStatsUpdated(count, "Guardado: ${finishedFile.name}")
            onSegmentCompleted(finishedFile)
        }
    }
}
