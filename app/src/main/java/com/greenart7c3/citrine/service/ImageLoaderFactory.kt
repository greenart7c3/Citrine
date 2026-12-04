package com.greenart7c3.citrine.service

import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import com.greenart7c3.citrine.data.RelayClient
import com.greenart7c3.citrine.okhttp.HttpClientManager
import okhttp3.Call

/**
 * Coil image loader whose network fetches route per-URL through the relay client's
 * Tor/proxy policy so `.onion` icons use the proxy and private/local addresses are never
 * fetched on behalf of untrusted metadata.
 */
class ImageLoaderFactory(private val relayClient: RelayClient) : SingletonImageLoader.Factory {
    override fun newImageLoader(context: PlatformContext): ImageLoader = ImageLoader.Builder(context)
        .components {
            add(
                OkHttpNetworkFetcherFactory(
                    callFactory = {
                        Call.Factory { request ->
                            val url = request.url.toString()
                            if (relayClient.isPrivateIp(url)) {
                                throw IllegalArgumentException("Blocked image fetch to private host: ${request.url.host}")
                            }
                            HttpClientManager.getHttpClient(relayClient.shouldUseProxyFor(url)).newCall(request)
                        }
                    },
                ),
            )
        }
        .build()
}
