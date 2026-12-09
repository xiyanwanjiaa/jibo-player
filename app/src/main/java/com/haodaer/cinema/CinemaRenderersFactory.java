package com.haodaer.cinema;

import android.content.Context;
import android.os.Handler;
import android.util.Log;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.audio.AudioRendererEventListener;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo;
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector;
import androidx.media3.exoplayer.video.VideoRendererEventListener;
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegAudioRenderer;
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegLibrary;
import io.github.anilbeesetti.nextlib.media3ext.ffdecoder.FfmpegVideoRenderer;
import java.util.ArrayList;

/**
 * Video and audio follow SEPARATE decoder policies (v0.7, Next Player style).
 *
 * <p>Video honors the user's four modes exactly as v0.5 did:
 * 0 = 硬件+ (MediaCodec first + FFmpeg fallback), 1 = 硬件 (MediaCodec
 * hardware only), 2 = 软件+ (MediaCodec system software only),
 * 3 = 软件 (FFmpeg preferred).
 *
 * <p>Audio is independent of the video mode and is always "MediaCodec first +
 * FFmpeg fallback": AC-3 / DTS / TrueHD tracks that have no system decoder
 * still get sound from FfmpegAudioRenderer even in the 硬件 mode (in v0.5 the
 * mode's EXTENSION_RENDERER_MODE_OFF switched the FFmpeg audio renderer off
 * together with the video one, leaving such tracks silent).
 *
 * <p>Why not extend NextLib's NextRenderersFactory: it is a {@code final}
 * class. This factory therefore extends Media3's DefaultRenderersFactory and
 * adds NextLib's FFmpeg renderers itself, following the same
 * extension-renderer pattern NextLib uses (MediaCodec renderers from super,
 * FFmpeg appended for ON, prepended for PREFER, skipped for OFF).
 */
@UnstableApi
public final class CinemaRenderersFactory extends DefaultRenderersFactory {

    private static final String TAG = "CinemaRenderersFactory";

    private final int mode;

    public CinemaRenderersFactory(Context context, int mode) {
        super(context);
        this.mode = mode;
    }

    @Override
    protected void buildVideoRenderers(
            Context context,
            int extensionRendererMode,
            MediaCodecSelector mediaCodecSelector,
            boolean enableDecoderFallback,
            Handler eventHandler,
            VideoRendererEventListener eventListener,
            long allowedVideoJoiningTimeMs,
            ArrayList<Renderer> out) {
        int extMode;
        MediaCodecSelector selector;
        boolean fallback;
        switch (mode) {
            case 1: // 硬件: MediaCodec hardware only, no FFmpeg video, no fallback.
                extMode = EXTENSION_RENDERER_MODE_OFF;
                selector = filterSelector(true);
                fallback = false;
                break;
            case 2: // 软件+: MediaCodec system software only, no FFmpeg video, no fallback.
                extMode = EXTENSION_RENDERER_MODE_OFF;
                selector = filterSelector(false);
                fallback = false;
                break;
            case 3: // 软件: FFmpeg video renderer preferred over MediaCodec.
                extMode = EXTENSION_RENDERER_MODE_PREFER;
                selector = MediaCodecSelector.DEFAULT;
                fallback = true;
                break;
            default: // 0 硬件+: MediaCodec first, FFmpeg as fallback/format filler.
                extMode = EXTENSION_RENDERER_MODE_ON;
                selector = MediaCodecSelector.DEFAULT;
                fallback = true;
                break;
        }
        super.buildVideoRenderers(
                context, extMode, selector, fallback,
                eventHandler, eventListener, allowedVideoJoiningTimeMs, out);
        if (extMode == EXTENSION_RENDERER_MODE_OFF) {
            return;
        }
        int extensionIndex = out.size();
        if (extMode == EXTENSION_RENDERER_MODE_PREFER) {
            extensionIndex = 0;
        }
        try {
            if (FfmpegLibrary.isAvailable()) {
                out.add(extensionIndex, new FfmpegVideoRenderer(
                        allowedVideoJoiningTimeMs, eventHandler, eventListener,
                        /* maxDroppedFramesToNotify= */ 50));
            }
        } catch (RuntimeException e) {
            Log.e(TAG, "Error instantiating FfmpegVideoRenderer", e);
        }
    }

    @Override
    protected void buildAudioRenderers(
            Context context,
            int extensionRendererMode,
            MediaCodecSelector mediaCodecSelector,
            boolean enableDecoderFallback,
            AudioSink audioSink,
            Handler eventHandler,
            AudioRendererEventListener eventListener,
            ArrayList<Renderer> out) {
        // Audio never follows the video mode: all system codecs stay available,
        // decoder fallback among them is on, and FfmpegAudioRenderer is
        // appended as the fallback for formats with no system decoder.
        super.buildAudioRenderers(
                context, EXTENSION_RENDERER_MODE_OFF, MediaCodecSelector.DEFAULT,
                /* enableDecoderFallback= */ true,
                audioSink, eventHandler, eventListener, out);
        try {
            if (FfmpegLibrary.isAvailable()) {
                out.add(new FfmpegAudioRenderer(eventHandler, eventListener, audioSink));
            }
        } catch (RuntimeException e) {
            Log.e(TAG, "Error instantiating FfmpegAudioRenderer", e);
        }
    }

    /** Hardware vs software is decided by MediaCodecInfo.hardwareAccelerated, never by name. */
    static MediaCodecSelector filterSelector(boolean wantHardware) {
        return (mimeType, requiresSecureDecoder, requiresTunnelingDecoder) -> {
            java.util.List<MediaCodecInfo> all = MediaCodecSelector.DEFAULT.getDecoderInfos(
                    mimeType, requiresSecureDecoder, requiresTunnelingDecoder);
            java.util.List<MediaCodecInfo> out = new ArrayList<>();
            for (MediaCodecInfo info : all) {
                if (info.hardwareAccelerated == wantHardware) {
                    out.add(info);
                }
            }
            return out;
        };
    }
}
