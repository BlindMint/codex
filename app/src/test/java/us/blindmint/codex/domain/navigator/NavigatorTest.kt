package us.blindmint.codex.domain.navigator

import android.os.Parcel
import android.os.Parcelable
import androidx.compose.runtime.Composable
import androidx.lifecycle.SavedStateHandle
import kotlinx.parcelize.Parcelize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class NavigatorTest {

    @Parcelize
    private data object RootScreen : Screen, Parcelable {
        @Composable
        override fun Content() {}
    }

    @Parcelize
    private data object HistoryTab : Screen, Parcelable {
        @Composable
        override fun Content() {}
    }

    @Parcelize
    private data object BrowseTab : Screen, Parcelable {
        @Composable
        override fun Content() {}
    }

    @Parcelize
    private data class DetailScreen(val id: Int, val sessionId: Long = 0L) : Screen, Parcelable {
        @Composable
        override fun Content() {}

        override fun isSameRouteAs(other: Screen): Boolean {
            return other is DetailScreen && other.id == id
        }
    }

    private fun assertBundleSerializable(handle: SavedStateHandle) {
        val bundle = handle.savedStateProvider().saveState()
        val parcel = Parcel.obtain()
        try {
            parcel.writeBundle(bundle)
            parcel.setDataPosition(0)
            val restored = parcel.readBundle(this::class.java.classLoader)
            assert(restored != null)
        } finally {
            parcel.recycle()
        }
    }

    @Test
    fun allMutations_storeConcreteArrayListAndSurviveBundleParceling() {
        val handle = SavedStateHandle()
        val navigator = Navigator(handle, RootScreen)

        assertSame(ArrayList::class.java, handle.get<Any>("items")!!::class.java)
        assertBundleSerializable(handle)

        navigator.push(DetailScreen(1))
        assertSame(ArrayList::class.java, handle.get<Any>("items")!!::class.java)
        assertBundleSerializable(handle)
        assertEquals(2, navigator.items.value.size)

        // Popping down to 1 item previously stored Collections$SingletonList -> NotSerializableException
        navigator.pop()
        assertSame(ArrayList::class.java, handle.get<Any>("items")!!::class.java)
        assertBundleSerializable(handle)
        assertEquals(listOf(RootScreen), navigator.items.value)

        // popToRootAndPush previously stored Arrays$ArrayList -> NotSerializableException
        navigator.popToRootAndPush(DetailScreen(2))
        assertSame(ArrayList::class.java, handle.get<Any>("items")!!::class.java)
        assertBundleSerializable(handle)
        assertEquals(listOf(RootScreen, DetailScreen(2)), navigator.items.value)

        navigator.switchTab(HistoryTab)
        assertSame(ArrayList::class.java, handle.get<Any>("items")!!::class.java)
        assertBundleSerializable(handle)
        assertEquals(listOf(RootScreen, HistoryTab), navigator.items.value)
    }

    @Test
    fun switchTab_boundsBackstackDepth() {
        val navigator = Navigator(SavedStateHandle(), RootScreen)

        navigator.switchTab(HistoryTab)
        navigator.switchTab(BrowseTab)
        navigator.switchTab(HistoryTab)
        navigator.switchTab(BrowseTab)
        assertEquals(listOf(RootScreen, BrowseTab), navigator.items.value)

        navigator.switchTab(RootScreen)
        assertEquals(listOf(RootScreen), navigator.items.value)
    }

    @Test
    fun push_allowsDifferentParameterizedScreenButDeduplicatesSameRoute() {
        val navigator = Navigator(SavedStateHandle(), RootScreen)

        navigator.push(DetailScreen(id = 1, sessionId = 100L))
        navigator.push(DetailScreen(id = 1, sessionId = 200L))
        assertEquals(2, navigator.items.value.size)

        navigator.push(DetailScreen(id = 2, sessionId = 300L))
        assertEquals(3, navigator.items.value.size)
        assertEquals(DetailScreen(id = 2, sessionId = 300L), navigator.items.value.last())
    }
}
