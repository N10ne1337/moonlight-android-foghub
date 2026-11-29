package com.limelight.foghub;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.widget.ImageView;

import com.limelight.R;

import org.json.JSONObject;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

final class FogHubArtwork {
    private static final int MAX_BYTES = 4 * 1024 * 1024;
    private static final OkHttpClient HTTP = new OkHttpClient.Builder()
            .followSslRedirects(false).callTimeout(12, TimeUnit.SECONDS).build();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(3, 3, 0, TimeUnit.SECONDS,
            new LinkedBlockingQueue<>());
    private final Map<ImageView, Load> pending = new HashMap<>();
    private final LruCache<String, Bitmap> cache = new LruCache<String, Bitmap>(
            (int) Math.min(8L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 16)) {
        @Override protected int sizeOf(String key, Bitmap bitmap) { return bitmap.getByteCount(); }
    };

    static String url(JSONObject game, boolean full) {
        String preferred = full ? "url_image" : "url_capsule_image";
        String fallback = full ? "url_capsule_image" : "url_image";
        String url = https(game.opt(preferred));
        return url.isEmpty() ? https(game.opt(fallback)) : url;
    }

    private static String https(Object value) {
        if (!(value instanceof String)) return "";
        String url = ((String) value).trim();
        if (url.startsWith("//")) url = "https:" + url;
        else if (url.startsWith("/")) url = "https://foghub.ru" + url;
        HttpUrl parsed = HttpUrl.parse(url);
        return parsed != null && parsed.isHttps() && parsed.username().isEmpty() && parsed.password().isEmpty()
                ? parsed.toString() : "";
    }

    void bind(ImageView target, String url, boolean full) {
        int maxSize = full ? 1440 : 384;
        String key = maxSize + " " + url;
        if (key.equals(target.getTag())) return;
        cancel(target);
        target.setTag(key);
        target.setClipToOutline(true);
        Bitmap bitmap = cache.get(key);
        target.setAlpha(bitmap == null ? 0.4f : 1f);
        if (bitmap != null) {
            target.setImageBitmap(bitmap);
            return;
        }
        target.setImageResource(R.drawable.no_app_image);
        if (url.isEmpty()) return;
        Load job = new Load(target, key, url, maxSize);
        pending.put(target, job);
        workers.execute(job);
    }

    void cancel(ImageView target) {
        target.setTag(null);
        Load job = pending.remove(target);
        if (job != null) {
            workers.remove(job);
            job.call.cancel();
        }
    }

    void transfer(ImageView from, ImageView to) {
        to.setTag(from.getTag());
        to.setClipToOutline(true);
        to.setAlpha(from.getAlpha());
        to.setImageDrawable(from.getDrawable());
        Load job = pending.remove(from);
        if (job != null) {
            job.target = to;
            pending.put(to, job);
        }
    }

    void cancelAll() {
        for (Load job : pending.values()) job.call.cancel();
        workers.getQueue().clear();
        pending.clear();
        main.removeCallbacksAndMessages(null);
    }

    void close() {
        cancelAll();
        workers.shutdownNow();
        cache.evictAll();
    }

    private final class Load implements Runnable {
        ImageView target;
        final String key;
        final int maxSize;
        final Call call;

        Load(ImageView target, String key, String url, int maxSize) {
            this.target = target;
            this.key = key;
            this.maxSize = maxSize;
            call = HTTP.newCall(new Request.Builder().url(url).build());
        }

        @Override public void run() {
            Bitmap bitmap = null;
            try (Response response = call.execute()) {
                ResponseBody body = response.body();
                int limit = maxSize <= 384 ? MAX_BYTES / 2 : MAX_BYTES;
                if (response.isSuccessful() && body.contentLength() <= limit &&
                        !body.source().request(limit + 1L) && !call.isCanceled()) {
                    byte[] bytes = body.source().readByteArray();
                    BitmapFactory.Options options = new BitmapFactory.Options();
                    options.inJustDecodeBounds = true;
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
                    int dimension = Math.max(options.outWidth, options.outHeight);
                    if (dimension > 0) {
                        options.inSampleSize = 1;
                        while (dimension / options.inSampleSize > maxSize) options.inSampleSize *= 2;
                        options.inJustDecodeBounds = false;
                        bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, options);
                    }
                }
            } catch (IOException ignored) {
                // The row keeps its placeholder when the CDN is offline or the row has been recycled.
            }
            if (call.isCanceled()) return;
            Bitmap result = bitmap;
            main.post(() -> {
                if (pending.get(target) != this) return;
                pending.remove(target);
                if (result != null) {
                    cache.put(key, result);
                    target.setAlpha(1f);
                    target.setImageBitmap(result);
                }
            });
        }
    }
}
