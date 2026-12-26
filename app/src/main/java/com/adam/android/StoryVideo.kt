package com.adam.android

import android.graphics.Bitmap
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer

object StoryVideo {

    private const val VIDEO_W = 1080
    private const val VIDEO_H = 1920
    private const val FPS = 5
    private const val VIDEO_BITRATE = 5_000_000
    private const val AUDIO_BITRATE = 96_000

    private data class DecodedAudio(val pcm: ByteArray, val sampleRate: Int, val channels: Int)

    private data class Sample(val data: ByteArray, val ptsUs: Long, val flags: Int)

    private data class Encoded(val format: MediaFormat, val samples: List<Sample>)

    fun create(outFile: File, bitmap: Bitmap, audioFile: File): Boolean {
        return runCatching {
            val audio = decodeAudio(audioFile) ?: return false
            val bytesPerSecond = audio.sampleRate * audio.channels * 2
            if (bytesPerSecond <= 0 || audio.pcm.isEmpty()) return false
            val durationUs = audio.pcm.size.toLong() * 1_000_000L / bytesPerSecond
            val video = encodeVideo(bitmap, durationUs) ?: return false
            val sound = encodeAudio(audio) ?: return false
            mux(outFile, video, sound)
        }.getOrDefault(false)
    }

    private fun decodeAudio(file: File): DecodedAudio? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            var trackIndex = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    inputFormat = format
                    break
                }
            }
            val format = inputFormat ?: return null
            if (trackIndex < 0) return null
            extractor.selectTrack(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            val codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()
            var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val out = ByteArrayOutputStream()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(10_000)
                    if (inIndex >= 0) {
                        val buffer = codec.getInputBuffer(inIndex)
                        val size = if (buffer != null) extractor.readSampleData(buffer, 0) else -1
                        if (size < 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIndex = codec.dequeueOutputBuffer(info, 10_000)
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val outputFormat = codec.outputFormat
                    sampleRate = outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                } else if (outIndex >= 0) {
                    if (info.size > 0) {
                        val buffer = codec.getOutputBuffer(outIndex)
                        if (buffer != null) {
                            val chunk = ByteArray(info.size)
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            buffer.get(chunk)
                            out.write(chunk)
                        }
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                }
            }
            codec.stop()
            codec.release()
            DecodedAudio(out.toByteArray(), sampleRate, channels)
        } catch (e: Exception) {
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun encodeVideo(bitmap: Bitmap, durationUs: Long): Encoded? {
        val scaled = Bitmap.createScaledBitmap(bitmap, VIDEO_W, VIDEO_H, true)
        val pixels = IntArray(VIDEO_W * VIDEO_H)
        scaled.getPixels(pixels, 0, VIDEO_W, 0, 0, VIDEO_W, VIDEO_H)
        val yData = ByteArray(VIDEO_W * VIDEO_H)
        val uData = ByteArray((VIDEO_W / 2) * (VIDEO_H / 2))
        val vData = ByteArray((VIDEO_W / 2) * (VIDEO_H / 2))
        convertColor(pixels, yData, uData, vData)

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, VIDEO_W, VIDEO_H).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, VIDEO_BITRATE)
            setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val samples = ArrayList<Sample>()
        var outFormat: MediaFormat? = null
        val info = MediaCodec.BufferInfo()
        val frameCount = ((durationUs * FPS) / 1_000_000L).toInt().coerceAtLeast(FPS)
        var framesQueued = 0
        var inputDone = false
        var outputDone = false
        while (!outputDone) {
            if (!inputDone) {
                val inIndex = codec.dequeueInputBuffer(10_000)
                if (inIndex >= 0) {
                    if (framesQueued < frameCount) {
                        val image = codec.getInputImage(inIndex)
                        if (image != null) {
                            fillImage(image, yData, uData, vData)
                            codec.queueInputBuffer(inIndex, 0, VIDEO_W * VIDEO_H * 3 / 2, framesQueued * 1_000_000L / FPS, 0)
                        } else {
                            codec.queueInputBuffer(inIndex, 0, 0, framesQueued * 1_000_000L / FPS, 0)
                        }
                        framesQueued++
                    } else {
                        codec.queueInputBuffer(
                            inIndex,
                            0,
                            0,
                            framesQueued * 1_000_000L / FPS,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM
                        )
                        inputDone = true
                    }
                }
            }
            val outIndex = codec.dequeueOutputBuffer(info, 10_000)
            if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                outFormat = codec.outputFormat
            } else if (outIndex >= 0) {
                if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    val buffer = codec.getOutputBuffer(outIndex)
                    if (buffer != null) {
                        val bytes = ByteArray(info.size)
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        buffer.get(bytes)
                        samples.add(Sample(bytes, info.presentationTimeUs, info.flags))
                    }
                }
                codec.releaseOutputBuffer(outIndex, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
            }
        }
        codec.stop()
        codec.release()
        val fmt = outFormat ?: return null
        if (samples.isEmpty()) return null
        return Encoded(fmt, samples)
    }

    private fun encodeAudio(audio: DecodedAudio): Encoded? {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, audio.sampleRate, audio.channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val samples = ArrayList<Sample>()
        var outFormat: MediaFormat? = null
        val info = MediaCodec.BufferInfo()
        val pcm = audio.pcm
        val bytesPerSecond = audio.sampleRate * audio.channels * 2
        var offset = 0
        var inputDone = false
        var outputDone = false
        while (!outputDone) {
            if (!inputDone) {
                val inIndex = codec.dequeueInputBuffer(10_000)
                if (inIndex >= 0) {
                    val buffer = codec.getInputBuffer(inIndex)
                    if (buffer != null && offset < pcm.size) {
                        buffer.clear()
                        val size = minOf(buffer.remaining(), pcm.size - offset, 4096)
                        buffer.put(pcm, offset, size)
                        codec.queueInputBuffer(inIndex, 0, size, offset.toLong() * 1_000_000L / bytesPerSecond, 0)
                        offset += size
                    } else {
                        codec.queueInputBuffer(
                            inIndex,
                            0,
                            0,
                            offset.toLong() * 1_000_000L / bytesPerSecond,
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM
                        )
                        inputDone = true
                    }
                }
            }
            val outIndex = codec.dequeueOutputBuffer(info, 10_000)
            if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                outFormat = codec.outputFormat
            } else if (outIndex >= 0) {
                if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    val buffer = codec.getOutputBuffer(outIndex)
                    if (buffer != null) {
                        val bytes = ByteArray(info.size)
                        buffer.position(info.offset)
                        buffer.limit(info.offset + info.size)
                        buffer.get(bytes)
                        samples.add(Sample(bytes, info.presentationTimeUs, info.flags))
                    }
                }
                codec.releaseOutputBuffer(outIndex, false)
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
            }
        }
        codec.stop()
        codec.release()
        val fmt = outFormat ?: return null
        if (samples.isEmpty()) return null
        return Encoded(fmt, samples)
    }

    private fun mux(outFile: File, video: Encoded, audio: Encoded): Boolean {
        var muxer: MediaMuxer? = null
        return try {
            val m = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            val videoTrack = m.addTrack(video.format)
            val audioTrack = m.addTrack(audio.format)
            m.start()
            val info = MediaCodec.BufferInfo()
            val merged = ArrayList<Pair<Int, Sample>>(video.samples.size + audio.samples.size)
            for (sample in video.samples) merged.add(videoTrack to sample)
            for (sample in audio.samples) merged.add(audioTrack to sample)
            merged.sortBy { it.second.ptsUs }
            for ((track, sample) in merged) {
                info.set(0, sample.data.size, sample.ptsUs, sample.flags)
                m.writeSampleData(track, ByteBuffer.wrap(sample.data), info)
            }
            m.stop()
            m.release()
            muxer = null
            true
        } catch (e: Exception) {
            runCatching { muxer?.release() }
            runCatching { outFile.delete() }
            false
        }
    }

    private fun convertColor(pixels: IntArray, yData: ByteArray, uData: ByteArray, vData: ByteArray) {
        val w = VIDEO_W
        val h = VIDEO_H
        val uvW = w / 2
        for (row in 0 until h) {
            for (col in 0 until w) {
                val rgb = pixels[row * w + col]
                val r = (rgb shr 16) and 0xFF
                val g = (rgb shr 8) and 0xFF
                val b = rgb and 0xFF
                val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                yData[row * w + col] = y.coerceIn(0, 255).toByte()
            }
        }
        for (row in 0 until h / 2) {
            for (col in 0 until uvW) {
                val rgb = pixels[(row * 2) * w + (col * 2)]
                val r = (rgb shr 16) and 0xFF
                val g = (rgb shr 8) and 0xFF
                val b = rgb and 0xFF
                val u = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).coerceIn(0, 255)
                val v = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).coerceIn(0, 255)
                uData[row * uvW + col] = u.toByte()
                vData[row * uvW + col] = v.toByte()
            }
        }
    }

    private fun fillImage(image: Image, yData: ByteArray, uData: ByteArray, vData: ByteArray) {
        val w = image.width
        val h = image.height
        putPlane(image.planes[0], yData, w, h)
        putPlane(image.planes[1], uData, w / 2, h / 2)
        putPlane(image.planes[2], vData, w / 2, h / 2)
    }

    private fun putPlane(plane: Image.Plane, src: ByteArray, width: Int, height: Int) {
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        if (buffer.limit() < buffer.capacity()) {
            runCatching { buffer.limit(buffer.capacity()) }
        }
        val capacity = buffer.capacity()
        for (row in 0 until height) {
            val srcBase = row * width
            val dstBase = row * rowStride
            if (pixelStride == 1 && dstBase + width <= capacity) {
                runCatching {
                    buffer.position(dstBase)
                    buffer.put(src, srcBase, width)
                }.onFailure {
                    for (col in 0 until width) {
                        val idx = dstBase + col
                        if (idx < capacity) buffer.put(idx, src[srcBase + col])
                    }
                }
            } else {
                for (col in 0 until width) {
                    val idx = dstBase + col * pixelStride
                    if (idx < capacity) buffer.put(idx, src[srcBase + col])
                }
            }
        }
    }
}
