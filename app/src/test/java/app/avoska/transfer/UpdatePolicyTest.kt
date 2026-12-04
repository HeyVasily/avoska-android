package app.avoska.transfer

import androidx.work.ExistingWorkPolicy
import androidx.work.WorkInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class UpdatePolicyTest {
    @Test
    fun onlyEnqueuedWorkThatAlreadyRanIsReplaced() {
        assertEquals(ExistingWorkPolicy.REPLACE, updatePolicy(WorkInfo.State.ENQUEUED, 1))
        assertEquals(ExistingWorkPolicy.KEEP, updatePolicy(WorkInfo.State.ENQUEUED, 0))
        for (state in WorkInfo.State.entries - WorkInfo.State.ENQUEUED) {
            assertEquals(ExistingWorkPolicy.KEEP, updatePolicy(state, 2))
        }
    }
}
