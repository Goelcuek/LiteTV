package dev.litetv.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import dev.litetv.net.Http

/** Plain GET data source for live HLS/DASH manifests and their segments. */
@OptIn(UnstableApi::class)
object LiveDataSource {
    class Factory : DataSource.Factory {
        private val delegate = OkHttpDataSource.Factory(Http.client).setUserAgent(Http.USER_AGENT)
        override fun createDataSource(): DataSource = delegate.createDataSource()
    }
}
