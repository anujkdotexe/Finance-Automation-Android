package com.financeautomation.presentation.components

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The text boxes keep their typing state while the screen around them is rebuilt. What is typed has to reach the
 * screen as it is now: the income form makes new fields once the captured details load, and a box that kept the
 * first callback wrote the typed note into the discarded field.
 */
class DebouncedTextStateCallbackTest {

    private class NoNodes : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(index: Int, instance: Unit) {}
        override fun insertBottomUp(index: Int, instance: Unit) {}
        override fun remove(index: Int, count: Int) {}
        override fun move(from: Int, to: Int, count: Int) {}
        override fun onClear() {}
    }

    @Test
    fun typingReachesTheCallbackOfTheLatestComposition() {
        val scope = CoroutineScope(Dispatchers.Unconfined + BroadcastFrameClock())
        val recomposer = Recomposer(scope.coroutineContext)
        val composition = Composition(NoNodes(), recomposer)
        val first = mutableListOf<String>()
        val second = mutableListOf<String>()
        var target = first
        var state: DebouncedTextState? = null

        fun compose() {
            val current = target
            composition.setContent {
                state = rememberDebouncedTextState(value = "", onValueChanged = { current.add(it) })
            }
        }

        compose()
        target = second
        compose()
        state!!.onValueChange(TextFieldValue("my note"))

        composition.dispose()
        recomposer.cancel()
        scope.cancel()
        assertEquals(emptyList<String>(), first)
        assertEquals(listOf("my note"), second)
    }
}
