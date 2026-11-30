package com.cabletv.player.util;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.bumptech.glide.Priority;
import com.bumptech.glide.load.DataSource;
import com.bumptech.glide.load.Options;
import com.bumptech.glide.load.data.DataFetcher;
import com.bumptech.glide.load.model.GlideUrl;
import com.bumptech.glide.load.model.ModelLoader;
import com.bumptech.glide.load.model.ModelLoaderFactory;
import com.bumptech.glide.load.model.MultiModelLoaderFactory;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.SSLContext;
import javax.net.ssl.X509TrustManager;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Glide {@link ModelLoader} backed by an {@link OkHttpClient} that uses {@link TlsCompat}, so
 * channel logos hosted over modern HTTPS chains (e.g. Let's Encrypt) also load on Android 5–7.
 */
public final class TlsGlideUrlLoader implements ModelLoader<GlideUrl, InputStream> {

    private final OkHttpClient mClient;

    private TlsGlideUrlLoader(OkHttpClient client) {
        mClient = client;
    }

    @Nullable
    @Override
    public LoadData<InputStream> buildLoadData(@NonNull GlideUrl model, int width, int height,
                                               @NonNull Options options) {
        return new LoadData<>(model, new OkHttpStreamFetcher(mClient, model));
    }

    @Override
    public boolean handles(@NonNull GlideUrl model) {
        return true;
    }

    public static final class Factory implements ModelLoaderFactory<GlideUrl, InputStream> {
        private final OkHttpClient mClient;

        public Factory(SSLContext sslContext, X509TrustManager trustManager) {
            OkHttpClient.Builder builder = new OkHttpClient.Builder()
                    .connectTimeout(8, TimeUnit.SECONDS)
                    .readTimeout(8, TimeUnit.SECONDS);
            if (sslContext != null && trustManager != null) {
                builder.sslSocketFactory(sslContext.getSocketFactory(), trustManager);
            }
            mClient = builder.build();
        }

        @NonNull
        @Override
        public ModelLoader<GlideUrl, InputStream> build(@NonNull MultiModelLoaderFactory multiFactory) {
            return new TlsGlideUrlLoader(mClient);
        }

        @Override
        public void teardown() {
            // Shared client lives with Glide's process-scoped registry.
        }
    }

    private static final class OkHttpStreamFetcher implements DataFetcher<InputStream>, Callback {
        private final OkHttpClient mClient;
        private final GlideUrl mUrl;
        private volatile Call mCall;
        private ResponseBody mResponseBody;
        private InputStream mStream;
        private DataCallback<? super InputStream> mCallback;

        OkHttpStreamFetcher(OkHttpClient client, GlideUrl url) {
            mClient = client;
            mUrl = url;
        }

        @Override
        public void loadData(@NonNull Priority priority,
                             @NonNull DataCallback<? super InputStream> callback) {
            mCallback = callback;
            Request.Builder requestBuilder = new Request.Builder().url(mUrl.toStringUrl());
            for (Map.Entry<String, String> header : mUrl.getHeaders().entrySet()) {
                requestBuilder.addHeader(header.getKey(), header.getValue());
            }
            mCall = mClient.newCall(requestBuilder.build());
            mCall.enqueue(this);
        }

        @Override
        public void onFailure(@NonNull Call call, @NonNull IOException e) {
            if (mCallback != null) {
                mCallback.onLoadFailed(e);
            }
        }

        @Override
        public void onResponse(@NonNull Call call, @NonNull Response response) {
            mResponseBody = response.body();
            if (response.isSuccessful() && mResponseBody != null) {
                mStream = mResponseBody.byteStream();
                if (mCallback != null) {
                    mCallback.onDataReady(mStream);
                }
            } else {
                if (mResponseBody != null) {
                    mResponseBody.close();
                    mResponseBody = null;
                }
                if (mCallback != null) {
                    mCallback.onLoadFailed(new IOException("HTTP " + response.code()));
                }
            }
        }

        @Override
        public void cleanup() {
            if (mStream != null) {
                try {
                    mStream.close();
                } catch (IOException ignored) {
                    // Best-effort cleanup.
                }
                mStream = null;
            }
            if (mResponseBody != null) {
                mResponseBody.close();
                mResponseBody = null;
            }
            mCallback = null;
        }

        @Override
        public void cancel() {
            Call local = mCall;
            if (local != null) {
                local.cancel();
            }
        }

        @NonNull
        @Override
        public Class<InputStream> getDataClass() {
            return InputStream.class;
        }

        @NonNull
        @Override
        public DataSource getDataSource() {
            return DataSource.REMOTE;
        }
    }
}
