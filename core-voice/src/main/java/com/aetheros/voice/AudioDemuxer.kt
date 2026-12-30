package com.aetheros.voice

import android.media.MediaExtractor
import android.media.MediaFormat

/**
 * Inspects media files for audio tracks using [MediaExtractor].
 *
 * This is the demux leg of the Bus B fallback chain (see [DualAudioBus]):
 * when AudioPlaybackCapture is unavailable, the app layer can demux the audio
 * track out of the media file being played instead of capturing playback.
 * This object only reports what tracks exist — extracting/decoding samples
 * belongs to the app layer that owns the playback session.
 *
 * Reporting is honest: a missing file, an unreadable container, or a file
 * with no audio track is stated as such, never papered over.
 */
object AudioDemuxer {

    /**
     * Returns a human-readable listing of the audio tracks in the file at
     * [path] (index, mime type, sample rate, channel count), or a sentence
     * explaining that there are none / the file could not be read.
     */
    fun extractAudioTrackInfo(path: String): String {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(path)
        } catch (e: Exception) {
            extractor.release()
            return "Could not open '$path' with MediaExtractor: ${e.message}"
        }

        try {
            val lines = mutableListOf<String>()
            for (index in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(index)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("audio/")) continue

                val sampleRate = intOrUnknown(format, MediaFormat.KEY_SAMPLE_RATE)
                val channels = intOrUnknown(format, MediaFormat.KEY_CHANNEL_COUNT)
                val bitRate = intOrUnknown(format, MediaFormat.KEY_BIT_RATE)
                lines += "track $index: mime=$mime, sampleRate=$sampleRate, " +
                    "channels=$channels, bitRate=$bitRate"
            }
            return if (lines.isEmpty()) {
                "No audio tracks found in '$path' (${extractor.trackCount} track(s) total)"
            } else {
                "Audio tracks in '$path':\n" + lines.joinToString("\n")
            }
        } catch (e: Exception) {
            return "Failed reading tracks of '$path': ${e.message}"
        } finally {
            extractor.release()
        }
    }

    /** True when the file at [path] contains at least one audio track. */
    fun hasAudioTrack(path: String): Boolean {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(path)
            for (index in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(index)
                    .getString(MediaFormat.KEY_MIME)
                if (mime != null && mime.startsWith("audio/")) return true
            }
            return false
        } catch (e: Exception) {
            return false
        } finally {
            extractor.release()
        }
    }

    private fun intOrUnknown(format: MediaFormat, key: String): String =
        try {
            if (format.containsKey(key)) format.getInteger(key).toString() else "unknown"
        } catch (e: Exception) {
            "unknown"
        }
}
