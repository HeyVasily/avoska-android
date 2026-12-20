package app.avoska.ui.files

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import org.junit.Assert.assertEquals
import org.junit.Test

class HeaderScrollTest {
    @Test
    fun theHeaderGoesFirstBothWaysAndOnlyForAListThatScrolls() {
        val header = HeaderScroll(flingVelocity = 300f).apply { measured(300) }
        var canScroll = true
        val list = header.connection { canScroll }

        // Down through the list: the header takes the scroll until it is hidden, then the list.
        assertEquals(Offset(0f, -200f), list.onPreScroll(Offset(0f, -200f), NestedScrollSource.UserInput))
        assertEquals(Offset(0f, -100f), list.onPreScroll(Offset(0f, -250f), NestedScrollSource.UserInput))
        assertEquals(300f, header.hidden)
        // Up: it comes back before the list moves.
        assertEquals(Offset(0f, 120f), list.onPreScroll(Offset(0f, 120f), NestedScrollSource.UserInput))
        assertEquals(180f, header.hidden)

        // A list that cannot scroll on keeps the header.
        header.show()
        canScroll = false
        assertEquals(Offset.Zero, list.onPreScroll(Offset(0f, -50f), NestedScrollSource.UserInput))

        // Fully hidden, it stays fully hidden as it grows or shrinks.
        header.scrollBy(-300f)
        header.measured(420)
        assertEquals(420f, header.hidden)
        header.measured(120)
        assertEquals(120f, header.hidden)
    }
}
