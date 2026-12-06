package app.avoska

import app.avoska.ui.settings.OpenSourceLicense
import app.avoska.ui.settings.parseOpenSourceLicenses
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class OpenSourceLicensesTest {
    private val syncthing = """
        {
            "id": "github.com/syncthing/syncthing",
            "name": "Syncthing",
            "version": "v1.30.0",
            "license": "MPL-2.0",
            "text": "Copyright notice\n\nFull license",
            "source": "https://github.com/syncthing/syncthing/tree/v1.30.0"
        }
    """.trimIndent()

    @Test
    fun preservesTextAndOptionalSource() {
        val entries = parseOpenSourceLicenses(
            """[$syncthing, {"id":"go","name":"Go","version":"1.26","license":"BSD-3-Clause","text":"Notice"}]""",
        )

        assertEquals(
            listOf(
                OpenSourceLicense(
                    "github.com/syncthing/syncthing",
                    "Syncthing",
                    "v1.30.0",
                    "MPL-2.0",
                    "Copyright notice\n\nFull license",
                    "https://github.com/syncthing/syncthing/tree/v1.30.0",
                ),
                OpenSourceLicense("go", "Go", "1.26", "BSD-3-Clause", "Notice", null),
            ),
            entries,
        )
    }

    @Test
    fun rejectsEmptyInventoryDuplicateIdsAndBlankLicenseText() {
        for (invalid in listOf(
            "[]",
            "[$syncthing,$syncthing]",
            """[{"id":"go","name":"Go","version":"1.26","license":"BSD-3-Clause","text":""}]""",
        )) {
            assertThrows(IllegalArgumentException::class.java) { parseOpenSourceLicenses(invalid) }
        }
    }
}
