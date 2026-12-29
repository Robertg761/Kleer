package app.kleer.ui

import coil3.ComponentRegistry
import coil3.Extras
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.intercept.Interceptor
import coil3.request.CachePolicy
import coil3.request.ErrorResult
import coil3.request.ImageResult
import coil3.request.SuccessResult
import coil3.size.Precision
import coil3.size.Scale
import coil3.size.Size
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers

// Skia allocates native pixels outside the JVM heap. Limit bursts while leaving CPU time for scrolling.
private val decodeParallelism = (Runtime.getRuntime().availableProcessors() * 2 / 3).coerceIn(2, 10)

/** The shared desktop loader. Addon URLs can contain credentials, so never initialize a disk cache. */
internal fun artworkLoaderBuilder(context: PlatformContext, components: ComponentRegistry.Builder.() -> Unit = {}): ImageLoader.Builder =
    ImageLoader.Builder(context)
        .diskCache(null)
        .diskCachePolicy(CachePolicy.DISABLED)
        .decoderCoroutineContext(Dispatchers.IO.limitedParallelism(decodeParallelism))
        .components {
            add(ArtworkRequestInterceptor())
            add(ArtworkJpegDecoder)
            components()
        }

/**
 * The same poster can be visible in several Home rows before the first copy reaches Coil's memory cache.
 * Keep the leading request tied to its own composition. If it leaves, a remaining caller takes its place.
 */
private class ArtworkRequestInterceptor : Interceptor {
    private data class Key(val url: String, val size: Size, val scale: Scale, val precision: Precision, val extras: Extras)
    private val pending = ConcurrentHashMap<Key, CompletableDeferred<ImageResult?>>()

    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val request = chain.request
        val url = request.data as? String ?: return chain.proceed()
        // Only combine ordinary URL requests. Custom fetchers and cache keys may identify different content.
        if (request.memoryCachePolicy != CachePolicy.ENABLED || request.networkCachePolicy != CachePolicy.ENABLED ||
            request.memoryCacheKey != null || request.memoryCacheKeyExtras.isNotEmpty() ||
            request.fetcherFactory != null || request.decoderFactory != null) return chain.proceed()
        val key = Key(url, chain.size, request.scale, request.precision, request.extras)
        val mine = CompletableDeferred<ImageResult?>()
        while (true) {
            val other = pending.putIfAbsent(key, mine) ?: break
            when (val result = other.await()) {
                is SuccessResult -> return result.copy(request = request)
                is ErrorResult -> return result.copy(request = request)
                null -> continue // The previous owner was cancelled.
            }
        }
        var result: ImageResult? = null
        try {
            result = chain.proceed()
            return result
        } finally {
            pending.remove(key)
            mine.complete(result)
        }
    }
}
