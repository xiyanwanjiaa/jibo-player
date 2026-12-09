package com.haodaer.cinema;

import android.content.Context;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.DefaultRenderersFactory;

/**
 * Entry point for the player's RenderersFactory (kept in Java: NextLib's
 * classes are Kotlin 1.9 while this project compiles with Kotlin 1.8, so
 * they are only ever referenced from Java — javac does not read Kotlin
 * metadata).
 *
 * <p>Since v0.7 the real work lives in {@link CinemaRenderersFactory}: the
 * video chain follows the four user modes, while the audio chain is always
 * "MediaCodec first + FFmpeg fallback", independent of the video mode.
 */
@UnstableApi
public final class DecoderFactories {

    private DecoderFactories() {}

    public static DefaultRenderersFactory create(Context context, int mode) {
        return new CinemaRenderersFactory(context, mode);
    }

    // v0.12.3: the v0.12 codec-capability page (CodecCaps) was removed
    // at the user's request, and with it this class's ffmpegAvailable /
    // ffmpegSupports bridge methods — their only caller. The FFmpeg
    // renderers themselves are untouched (CinemaRenderersFactory).
}
