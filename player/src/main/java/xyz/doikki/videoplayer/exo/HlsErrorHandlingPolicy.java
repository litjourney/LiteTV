package xyz.doikki.videoplayer.exo;

import androidx.annotation.NonNull;

import androidx.media3.common.C;
import androidx.media3.common.ParserException;
import androidx.media3.datasource.HttpDataSource;
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy;
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy;

import java.io.FileNotFoundException;
import java.io.IOException;

/**
 * Custom HLS load error handling policy:
 * <ul>
 *   <li>Fail fast on non-recoverable errors (manifest/container parse errors, permanent HTTP 4xx
 *       on manifests) so {@link ExoMediaPlayer} can immediately retry as progressive or fail over
 *       to the channel's backup source.</li>
 *   <li>Use short, bounded retries on transient media-segment IO errors.</li>
 * </ul>
 */
public class HlsErrorHandlingPolicy extends DefaultLoadErrorHandlingPolicy {

    static final int MAX_RETRIES = 3;
    static final long RETRY_DELAY_MS = 500;

    public HlsErrorHandlingPolicy() {
        super();
    }

    @Override
    public long getRetryDelayMsFor(@NonNull LoadErrorHandlingPolicy.LoadErrorInfo loadErrorInfo) {
        if (isNonRecoverableError(loadErrorInfo)) {
            return C.TIME_UNSET;
        }
        if (isRetryableMediaChunkError(loadErrorInfo)) {
            return RETRY_DELAY_MS;
        }
        return super.getRetryDelayMsFor(loadErrorInfo);
    }

    @Override
    public int getMinimumLoadableRetryCount(int dataType) {
        if (dataType == C.DATA_TYPE_MEDIA) {
            return MAX_RETRIES;
        }
        return super.getMinimumLoadableRetryCount(dataType);
    }

    @Override
    public LoadErrorHandlingPolicy.FallbackSelection getFallbackSelectionFor(
            @NonNull FallbackOptions fallbackOptions,
            @NonNull LoadErrorInfo loadErrorInfo) {
        return super.getFallbackSelectionFor(fallbackOptions, loadErrorInfo);
    }

    private static boolean isNonRecoverableError(@NonNull LoadErrorInfo loadErrorInfo) {
        IOException error = loadErrorInfo.exception;
        if (error instanceof ParserException
                || error instanceof FileNotFoundException
                || error instanceof HttpDataSource.CleartextNotPermittedException) {
            return true;
        }
        if (loadErrorInfo.mediaLoadData.dataType == C.DATA_TYPE_MANIFEST
                && error instanceof HttpDataSource.InvalidResponseCodeException) {
            int code = ((HttpDataSource.InvalidResponseCodeException) error).responseCode;
            return code == 401 || code == 403 || code == 404 || code == 410;
        }
        return false;
    }

    private static boolean isRetryableMediaChunkError(@NonNull LoadErrorInfo loadErrorInfo) {
        return loadErrorInfo.mediaLoadData.dataType == C.DATA_TYPE_MEDIA
                && loadErrorInfo.exception != null;
    }
}
