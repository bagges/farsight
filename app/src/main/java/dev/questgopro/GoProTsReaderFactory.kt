package dev.questgopro

import android.util.SparseArray
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsPayloadReader

/**
 * The Hero 12 preview stream declares extra streams besides H.264 video:
 * AAC audio (0x0F), an unknown stream (0x80) and an AC-3 stream (0x81) that never carries
 * valid frames. ExoPlayer waits for every declared track to report a format, so the AC-3
 * stream stalls playback forever. This factory reads only the video.
 * Audio is skipped on purpose: an audio track becomes the playback clock and adds latency.
 */
class GoProTsReaderFactory : TsPayloadReader.Factory {

    private val delegate = DefaultTsPayloadReaderFactory(
        DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
            DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS or
            DefaultTsPayloadReaderFactory.FLAG_IGNORE_AAC_STREAM
    )

    override fun createInitialPayloadReaders(): SparseArray<TsPayloadReader> =
        delegate.createInitialPayloadReaders()

    override fun createPayloadReader(streamType: Int, esInfo: TsPayloadReader.EsInfo): TsPayloadReader? =
        if (streamType == STREAM_TYPE_H264) delegate.createPayloadReader(streamType, esInfo) else null

    private companion object {
        const val STREAM_TYPE_H264 = 0x1B
    }
}
