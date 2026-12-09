package app.kleer.ui

import coil.request.CachePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtworkCacheTest {
    @Test fun picturesFromThePublicCatalogSitesAreKeptOnTheDevice() {
        listOf(
            "https://images.metahub.space/poster/small/tt0903747/img",
            "https://images.metahub.space/background/medium/tt0903747/img",
            "https://episodes.metahub.space/tt0903747/1/1/w780.jpg",
            "https://image.tmdb.org/t/p/w780/ydlY3iPfeOAvu8gVqrxPoMvzNCn.jpg",
            "https://media.kitsu.app/anime/poster_images/7442/medium.jpg",
            "https://media.kitsu.io/anime/poster_images/7442/medium.jpg?1597604210",
            "https://assets.fanart.tv/fanart/attack-on-titan-551eb271053e8.jpg",
            "https://artworks.thetvdb.com/banners/posters/81189-10.jpg",
            "https://m.media-amazon.com/images/M/abc._V1_.jpg",
            "HTTPS://Images.MetaHub.Space/logo/medium/tt0903747/img",
        ).forEach { assertTrue(it, ArtworkCache.keepsOnDevice(it)) }
    }

    @Test fun anythingElseIsStillFetchedFreshEachLaunch() {
        listOf(
            null, "", "   ", "not a url", "content://media/1",
            "http://images.metahub.space/poster/small/tt0903747/img",
            "https://comet.elfhosted.com/abc123token/poster.jpg",
            "https://my-addon.example.com/poster.jpg",
            "https://192.168.1.20:11470/poster.jpg",
            "https://metahub.space.evil.example/poster.jpg",
            "https://evilmetahub.space/poster.jpg",
            "https://user:secret@image.tmdb.org/t/p/w780/x.jpg",
            "https://image.tmdb.org:8443/t/p/w780/x.jpg",
        ).forEach { assertFalse(it.toString(), ArtworkCache.keepsOnDevice(it)) }
    }

    @Test fun thePolicyFollowsTheRule() {
        assertEquals(CachePolicy.ENABLED, ArtworkCache.policy("https://image.tmdb.org/t/p/w500/x.jpg"))
        assertEquals(CachePolicy.DISABLED, ArtworkCache.policy("https://my-addon.example.com/poster.jpg"))
    }
}
