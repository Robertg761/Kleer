package android.provider

import android.content.ContentResolver
import android.net.Uri

object Settings {
    object Global {
        const val ANIMATOR_DURATION_SCALE = "animator_duration_scale"
        @JvmStatic fun getUriFor(name: String): Uri = Uri.parse("content://settings/global/$name")
        /** KLEER_REDUCE_MOTION=1 turns decorative motion off, like animator scale 0 on Android. */
        @JvmStatic fun getFloat(@Suppress("UNUSED_PARAMETER") resolver: ContentResolver, name: String, fallback: Float): Float =
            if (name == ANIMATOR_DURATION_SCALE && System.getenv("KLEER_REDUCE_MOTION") == "1") 0f else fallback
    }
}
