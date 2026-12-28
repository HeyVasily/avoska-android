package app.avoska

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

/** The app's own texts, as they are in the resources. */
class AppTextsTest {
    private val texts = Regex("<string name=\"(\\w+)\"[^>]*>(.*?)</string>", RegexOption.DOT_MATCHES_ALL)
        .findAll(File("src/main/res/values/strings.xml").readText()).associate { it.groupValues[1] to it.groupValues[2] }

    @Test
    fun aTextNeitherPromisesWhatIsThereNorNamesAButtonThatIsNot() {
        // The bar's button after a failure is Try again, and nothing in the bar may be left to press.
        for (gone in listOf("prototype build", "will be listed", "press Sync")) {
            assertEquals(gone, emptyList<String>(), texts.filterValues { it.contains(gone, ignoreCase = true) }.keys.toList())
        }
    }
}
