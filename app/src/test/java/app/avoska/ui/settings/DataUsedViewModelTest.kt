package app.avoska.ui.settings

import androidx.lifecycle.viewModelScope
import app.avoska.AppSettings
import app.avoska.engine.DataUsed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.YearMonth

@OptIn(ExperimentalCoroutinesApi::class)
class DataUsedViewModelTest {
    private val december = YearMonth.of(2026, 12)

    @Test
    fun showsThisMonthFirstThenEarlierMonthsAndFollowsNewCounts() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val settings = AppSettings()
        val model = DataUsedViewModel(settings) { december }
        try {
            assertEquals("this month shows before anything was counted", listOf(MonthDataUsed(december, DataUsed())), model.months.value)
            val collector = launch { model.months.collect {} }
            settings.addDataUsed(YearMonth.of(2026, 10), DataUsed(local = 1, internet = 2))
            settings.addDataUsed(YearMonth.of(2026, 11), DataUsed(local = 3, internet = 4))
            settings.addDataUsed(december, DataUsed(local = 5, internet = 6))
            settings.addDataUsed(december, DataUsed(internet = 10))
            runCurrent()
            assertEquals(
                listOf(
                    MonthDataUsed(december, DataUsed(local = 5, internet = 16)),
                    MonthDataUsed(YearMonth.of(2026, 11), DataUsed(local = 3, internet = 4)),
                    MonthDataUsed(YearMonth.of(2026, 10), DataUsed(local = 1, internet = 2)),
                ),
                model.months.value,
            )
            collector.cancel()
        } finally {
            model.viewModelScope.cancel()
            // Cancellation finishes on the test Main dispatcher, before it is reset.
            runCurrent()
            Dispatchers.resetMain()
        }
    }
}
