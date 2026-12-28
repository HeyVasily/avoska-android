package app.avoska.backup

import app.avoska.AppSettings
import app.avoska.Sort
import app.avoska.SortOrder
import app.avoska.engine.CachedStatus
import app.avoska.engine.DataUsed
import app.avoska.engine.DemoData
import app.avoska.engine.Device
import app.avoska.engine.NetworkLevel
import app.avoska.engine.SelectionStore
import app.avoska.engine.SharedFolder
import app.avoska.engine.StatusCache
import app.avoska.engine.SyncLevels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.YearMonth

class BackupTest {
    @get:Rule val tmp = TemporaryFolder()

    private val own = DemoData.THIS_DEVICE_ID
    private val laptop = DemoData.LAPTOP_ID
    private val nas = DemoData.NAS_ID

    /** A phone with a laptop sharing Movies, and a NAS that holds Books only under a folder password. */
    private fun phone(files: File) {
        AppSettings(File(files, "settings.properties")).apply {
            setChangesLevel(NetworkLevel.EVERYWHERE)
            setLargeBytes(20_000_000)
            setPlayWithScreenOff(false)
            addDataUsed(YearMonth.of(2026, 12), DataUsed(local = 5, internet = 7))
        }
        StatusCache(File(files, "status.json")).save(CachedStatus(
            thisDeviceId = own,
            devices = listOf(Device(laptop, "Laptop", connected = false), Device(nas, "NAS", connected = false, untrusted = true)),
            folders = listOf(
                SharedFolder("movies", "Movies", 2, deviceIds = listOf(laptop, nas), passwordDeviceIds = setOf(nas)),
                SharedFolder("books", "Books", 1, deviceIds = listOf(nas), passwordDeviceIds = setOf(nas)),
            ),
            knownAddresses = mapOf(laptop to listOf("tcp://192.0.2.10:22000")),
        ))
        SelectionStore(File(files, "selection.json")).set("movies", "Trips", keep = true)
        File(files, "syncthing").mkdirs()
        File(files, "syncthing/key.pem").writeText("PRIVATE KEY")
    }

    @Test
    fun theDocumentRoundTripsWithoutIdentityAddressesOrPasswordShares() {
        phone(tmp.root)
        val document = checkNotNull(BackupSource(tmp.root).read())
        val text = document.encode().toString(Charsets.UTF_8)

        assertEquals(document, BackupDocument.decode(document.encode()))
        assertEquals(listOf(BackupComputer(laptop, "Laptop"), BackupComputer(nas, "NAS", untrusted = true)), document.computers)
        assertEquals(listOf(BackupFolder("movies", "Movies", listOf(laptop), mapOf("Trips" to true))), document.folders)
        assertEquals(SyncLevels(NetworkLevel.EVERYWHERE, NetworkLevel.WIFI, 20_000_000), document.settings.levels)
        for (absent in listOf(own, "192.0.2.10", "PRIVATE KEY", "dataUsed", "books")) {
            assertFalse("the backup holds $absent", text.contains(absent))
        }
    }

    @Test
    fun aRestoreReplacesTheSettingsAndAddsOnlyWhatIsMissing() {
        phone(tmp.root)
        val document = checkNotNull(BackupSource(tmp.root).read())
        val target = tmp.newFolder("other")
        val settings = AppSettings(File(target, "settings.properties")).apply {
            addDataUsed(YearMonth.of(2026, 11), DataUsed(local = 1, internet = 1))
        }
        val selection = SelectionStore(File(target, "selection.json")).apply { set("movies", "Series", keep = true) }

        val added = applyLocalRestore(document, settings, selection, hasFolder = { it == "movies" }, hasComputer = { it == laptop })

        assertTrue(added)
        val prefs = settings.preferences.value
        assertEquals(SyncLevels(NetworkLevel.EVERYWHERE, NetworkLevel.WIFI, 20_000_000), prefs.levels)
        assertFalse(prefs.playWithScreenOff)
        assertTrue(prefs.restoreNotice)
        assertEquals("the phone's own data used stays", 1, prefs.dataUsed.size)
        assertEquals("the folder the phone has keeps its selection", mapOf("Series" to true), selection.snapshot("movies"))
    }

    @Test
    fun theSortDirectionIsKeptAndAnOlderBackupHasTheUsualOne() {
        phone(tmp.root)
        val sort = Sort(SortOrder.DATE, reversed = true)
        AppSettings(File(tmp.root, "settings.properties")).setSort(sort)
        val document = checkNotNull(BackupSource(tmp.root).read())
        val restored = AppSettings().apply { restore(checkNotNull(BackupDocument.decode(document.encode())).settings) }
        assertEquals(sort, restored.preferences.value.sort)

        val older = document.encode().toString(Charsets.UTF_8).replace(",\"sortReversed\":true", "")
        assertEquals(Sort(SortOrder.DATE), checkNotNull(BackupDocument.decode(older.toByteArray())).settings.sort)
    }

    @Test
    fun aGoogleRestoreSeedsTheStatusAndTheSelectionOfAnEmptyInstall() {
        phone(tmp.root)
        val document = checkNotNull(BackupSource(tmp.root).read())
        val target = tmp.newFolder("new")
        val cache = StatusCache(File(target, "status.json"))
        val selection = SelectionStore(File(target, "selection.json"))

        applyLocalRestore(document, AppSettings(), selection, { false }, { false }, cache)

        assertEquals(mapOf("Trips" to true), selection.snapshot("movies"))
        val seeded = checkNotNull(cache.load())
        assertEquals("", seeded.thisDeviceId)
        assertEquals(listOf("movies"), seeded.folders.map { it.id })
        assertEquals(listOf(nas), seeded.devices.filter { it.untrusted }.map { it.id })
    }

    @Test
    fun aKeptIdentityAsksOnlyForComputersThatKnewTheReplacedOne() {
        phone(tmp.root)
        val document = checkNotNull(BackupSource(tmp.root).read())
        val books = PasswordFolder("books", "Books", mapOf("Novels" to true), listOf(PasswordShare(nas, "secret")))
        fun notice(name: String, secrets: BackupSecrets?, had: Boolean, keepsId: Boolean = secrets?.identity != null): Boolean {
            val target = tmp.newFolder(name)
            val settings = AppSettings()
            val selection = SelectionStore(File(target, "selection.json"))
            applyLocalRestore(document, settings, selection, { false }, { false }, secrets = secrets, keepsId = keepsId, hadComputers = had)
            assertEquals(if (secrets == null) emptyMap() else mapOf("Novels" to true), selection.snapshot("books"))
            return settings.preferences.value.restoreNotice
        }
        val identity = DeviceIdentity("certificate", "key")
        assertFalse(notice("first screen", BackupSecrets(identity, listOf(books)), had = false))
        assertTrue(notice("in use", BackupSecrets(identity, listOf(books)), had = true))
        assertTrue(notice("new ID", BackupSecrets(null, listOf(books)), had = false))
        assertTrue(notice("plain", null, had = false))
        // A kill came after the install: the record no longer holds the identity.
        assertFalse(notice("installed, first screen", null, had = false, keepsId = true))
        assertTrue(notice("installed, in use", null, had = true, keepsId = true))
    }

    @Test
    fun aBadFileIsRefusedWhole() {
        phone(tmp.root)
        val good = checkNotNull(BackupSource(tmp.root).read()).encode().toString(Charsets.UTF_8)
        val bad = listOf(
            "not json",
            good.replace("avoska-settings", "other-app"),
            good.replace("\"version\":2", "\"version\":3"),
            good.replace(laptop, laptop.dropLast(1) + "B"),
            good.replace("\"changesNetwork\":\"EVERYWHERE\"", "\"changesNetwork\":\"SOMETIMES\""),
            // Large files wider than changes.
            good.replace("\"changesNetwork\":\"EVERYWHERE\"", "\"changesNetwork\":\"LOCAL\""),
            good.replace("\"largeFileBytes\":20000000", "\"largeFileBytes\":7"),
            // Version 1 has the single setting instead.
            good.replace("\"version\":2", "\"version\":1"),
            good.replace("\"keep\":{\"Trips\":true}", "\"keep\":{\"Trips\":\"yes\"}"),
            good.replace("\"untrusted\":true", "\"untrusted\":\"yes\""),
            // Syncthing could not add a folder with such an ID, so the restore would never end.
            good.replace("\"id\":\"movies\"", "\"id\":\"..\""),
            good.replace("\"id\":\"movies\"", "\"id\":\"a/b\""),
            good + " ".repeat(BackupDocument.MAX_BYTES),
        )
        for (text in bad) assertNull(text.take(80), BackupDocument.decode(text.toByteArray()))
    }

    @Test
    fun aVersionOneDocumentMapsItsSyncNetworkWithoutWidening() {
        phone(tmp.root)
        val v2 = checkNotNull(BackupSource(tmp.root).read()).encode().toString(Charsets.UTF_8)
        val v1 = Regex("\"changesNetwork\":\"\\w+\",\"largeNetwork\":\"\\w+\",\"largeFileBytes\":\\d+")
            .replace(v2.replace("\"version\":2", "\"version\":1"), "\"syncNetwork\":\"OFF\"")
        val settings = checkNotNull(BackupDocument.decode(v1.toByteArray())).settings
        assertEquals(SyncLevels(NetworkLevel.LOCAL, NetworkLevel.LOCAL), settings.levels)
        assertFalse(settings.backgroundSync)
        val any = checkNotNull(BackupDocument.decode(v1.replace("\"OFF\"", "\"ANY\"").toByteArray())).settings
        assertEquals(SyncLevels(NetworkLevel.EVERYWHERE, NetworkLevel.EVERYWHERE), any.levels)
        assertTrue(any.backgroundSync)
    }

    @Test
    fun aBackupRunWritesOnlyAChangedDocumentOverAnEncryptedTransport() {
        phone(tmp.root)
        val source = BackupSource(tmp.root)

        assertEquals(BackupStep.Keep("", current = false), backupStep(enabled = true, protected = false, oldState = "", document = source::read))
        val write = backupStep(enabled = true, protected = true, oldState = "", document = source::read) as BackupStep.Write
        assertEquals(BackupStep.Keep(write.state, current = true), backupStep(true, true, write.state, source::read))
        assertEquals(BackupStep.Keep(write.state, current = false), backupStep(true, true, write.state) { null })
        assertEquals(BackupStep.Delete, backupStep(enabled = false, protected = true, oldState = write.state, document = source::read))
        val off = BackupStep.Delete.state
        assertEquals(BackupStep.Keep(off, current = true), backupStep(enabled = false, protected = true, oldState = off, document = source::read))

        // Switched off, Google holds no copy: Settings shows no date when it is turned on again.
        val dated = BackupRecord.State(1_000, unencrypted = false)
        assertEquals(BackupRecord.State(null, false), nextRecord(dated, enabled = false, BackupStep.Delete, encrypted = true, transfer = false, now = 2_000))
        assertEquals(BackupRecord.State(2_000, false), nextRecord(dated, enabled = true, write, encrypted = true, transfer = false, now = 2_000))
        assertNull(nextRecord(dated, enabled = true, write, encrypted = false, transfer = true, now = 2_000))
    }

    @Test
    fun aLostSelectionLeavesTheCopyInTheBackupAsItIs() {
        phone(tmp.root)
        assertTrue(BackupSource(tmp.root).read() != null)
        val file = File(tmp.root, "selection.json").apply { writeText("{not json") }
        assertNull(BackupSource(tmp.root).read())
        val selection = SelectionStore(file).apply { set("movies", "Series", keep = true) }
        assertNull("the choices made since are not the whole selection", BackupSource(tmp.root).read())
        assertTrue(selection.confirm())
        assertEquals(mapOf("Series" to true), BackupSource(tmp.root).read()?.folders?.single()?.keep)
    }

    @Test
    fun aRestoreGivesALostSelectionBackAlsoToAFolderThePhoneHas() {
        phone(tmp.root)
        val document = checkNotNull(BackupSource(tmp.root).read())
        val file = File(tmp.root, "selection.json").apply { writeText("{not json") }
        val selection = SelectionStore(file).apply { set("movies", "Series", keep = true) }
        applyLocalRestore(document, AppSettings(), selection, hasFolder = { true }, hasComputer = { true })
        assertEquals(mapOf("Trips" to true, "Series" to true), SelectionStore(file).snapshot("movies"))
    }

    @Test
    fun aBackupDuringAPendingRestoreKeepsWhatTheRestoreStillAdds() {
        phone(tmp.root)
        val source = BackupSource(tmp.root)
        val current = checkNotNull(source.read())
        val desktop = DemoData.SCANNED_DEVICE_ID
        val restore = current.copy(
            computers = current.computers + BackupComputer(desktop, "Desktop") + BackupComputer(own, "This phone"),
            folders = current.folders + BackupFolder("music", "Music", listOf(desktop, own), mapOf("" to true)),
        )
        val secrets = BackupSecrets(DeviceIdentity("certificate", "PRIVATE KEY"), listOf(PasswordFolder("safe", "Safe", emptyMap(), listOf(PasswordShare(nas, "secret")))))
        source.pending.write(restore, localApplied = true, secrets = secrets)

        val merged = checkNotNull(source.read())
        for (absent in listOf("PRIVATE KEY", "certificate", "secret", "safe")) assertFalse(merged.encode().toString(Charsets.UTF_8).contains(absent))

        assertEquals(listOf(laptop, nas, desktop), merged.computers.map { it.id })
        assertEquals(BackupFolder("music", "Music", listOf(desktop), mapOf("" to true)), merged.folders.last())
        assertEquals(merged, BackupDocument.decode(merged.encode()))
    }

    private val certificate = checkNotNull(javaClass.getResource("/backup/certificate.txt")).readText()
    private val certificateId = "RGQ5EWL-HQUESEI-3X5I7MW-4SAFQSZ-XD2UNGT-RJLECAK-DMO4UUH-FGQDGA2"

    /** [phone] with an identity that its status knows. */
    private fun phoneWithIdentity(files: File): DeviceIdentity {
        phone(files)
        val cache = StatusCache(File(files, "status.json"))
        cache.save(checkNotNull(cache.load()).copy(thisDeviceId = certificateId))
        File(files, "syncthing/cert.pem").writeText(certificate)
        return DeviceIdentity(certificate, "PRIVATE KEY")
    }

    @Test
    fun theIdentityGoesOnlyToABackupEncryptedOnThePhone() {
        val entity = "entity".toByteArray()
        fun step(old: String, enabled: Boolean = true, encrypted: Boolean = true, transfer: Boolean = false, readable: Boolean = true) =
            identityStep(enabled, encrypted, transfer, old) { if (readable) PhoneIdentity.Current(entity) else PhoneIdentity.Unknown }

        val written = step("") as IdentityStep.Write
        assertEquals(entity, written.entity)
        val stored = written.state
        assertEquals(IdentityStep.Keep(stored, current = true), step(stored))
        assertTrue("another identity", step("older") is IdentityStep.Write)
        assertEquals(IdentityStep.Keep(stored), step(stored, readable = false))
        // A transfer neither carries nor changes it, whatever else its transport says.
        for (encrypted in listOf(false, true)) for (old in listOf("", stored, "none")) {
            assertEquals(IdentityStep.Keep(old), step(old, encrypted = encrypted, transfer = true))
        }
        // Without encryption or with the switch off the stored copy goes, once.
        for (old in listOf("", stored)) {
            assertEquals(IdentityStep.Delete, step(old, encrypted = false))
            assertEquals(IdentityStep.Delete, step(old, enabled = false))
        }
        val gone = IdentityStep.Delete.state
        assertEquals(IdentityStep.Keep(gone), step(gone, encrypted = false))
        assertEquals(IdentityStep.Keep(gone), step(gone, enabled = false))
        assertTrue("on again", step(gone) is IdentityStep.Write)
    }

    @Test
    fun theBackupStateReadsWhatEarlierVersionsKept() {
        val state = BackupState("abc", "none")
        assertEquals(state, BackupState.decode(state.encode()))
        assertEquals(BackupState("abc", ""), BackupState.decode("abc"))
        assertEquals(BackupState("off", ""), BackupState.decode("off"))
        assertEquals(BackupState(), BackupState.decode(""))
    }

    @Test
    fun aRestoreReturnsTheIdentityToThisPhoneOnly() {
        val identity = phoneWithIdentity(tmp.root)
        val source = BackupSource(tmp.root)
        val settings = checkNotNull(source.read()).encode()
        val entity = (source.identity("this phone", wasReset = false) as PhoneIdentity.Current).entity
        assertFalse("the document has no identity", settings.toString(Charsets.UTF_8).contains("PRIVATE KEY"))
        assertFalse("the entity does not name the phone", entity.toString(Charsets.UTF_8).contains("this phone"))

        var installs = 0
        fun restored(settings: ByteArray?, identity: ByteArray?, androidId: String? = "this phone"): PendingRestore.Pending? {
            val target = BackupSource(tmp.newFolder("install ${installs++}"))
            assertEquals(settings != null && BackupDocument.decode(settings) != null, target.restore(settings, identity, androidId))
            return target.pending.read()
        }
        assertEquals(PendingRestore.Pending(checkNotNull(source.read()), false, BackupSecrets(identity)), restored(settings, entity))
        val alone = PendingRestore.Pending(checkNotNull(source.read()), false)
        assertEquals("another phone", alone, restored(settings, entity, "another phone"))
        for (unknown in listOf(null, "")) assertEquals("no ANDROID_ID", alone, restored(settings, entity, unknown))
        assertEquals(alone, restored(settings, null))
        val text = entity.toString(Charsets.UTF_8)
        val bad = listOf(
            "", "{", text.dropLast(5), text.replace("\"version\":1", "\"version\":2"), text.replace("\"androidId\"", "\"other\""),
            text.replace("PRIVATE KEY", ""), text.replace("PRIVATE KEY", "k".repeat(DeviceIdentity.MAX_PEM + 1)), text + " ".repeat(IdentityEntity.MAX_BYTES),
        )
        for (entry in bad) assertEquals(entry.take(40), alone, restored(settings, entry.toByteArray()))
        // The identity never comes back alone.
        assertNull(restored(null, entity))
        assertNull(restored("{}".toByteArray(), entity))
    }

    @Test
    fun onlyTheIdentityThePhoneRunsWithIsBackedUp() {
        val identity = phoneWithIdentity(tmp.root)
        val source = BackupSource(tmp.root)
        for (wasReset in listOf(false, true)) {
            assertEquals(identity, IdentityEntity.decode((source.identity("phone", wasReset) as PhoneIdentity.Current).entity, "phone"))
            for (unknown in listOf(null, "", " ")) assertEquals(PhoneIdentity.Unknown, source.identity(unknown, wasReset))
        }
        source.pending.write(checkNotNull(source.read()), localApplied = true, secrets = BackupSecrets(DeviceIdentity("next", "next")))
        for (wasReset in listOf(false, true)) assertEquals("a restore replaces it", PhoneIdentity.Unknown, source.identity("phone", wasReset))
        source.pending.clear()
        val cache = StatusCache(File(tmp.root, "status.json"))
        cache.save(checkNotNull(cache.load()).copy(thisDeviceId = own))
        for (wasReset in listOf(false, true)) assertEquals("Syncthing has not started with it", PhoneIdentity.Unknown, source.identity("phone", wasReset))
    }

    @Test
    fun afterAResetTheStoredIdentityGoesOnceTheOldOneIsCertainlyGone() {
        val outdated = { PhoneIdentity.Outdated }
        assertEquals(IdentityStep.Delete, identityStep(enabled = true, encrypted = true, transfer = false, "stored", outdated))
        assertEquals("a transfer changes nothing", IdentityStep.Keep("stored"), identityStep(enabled = true, encrypted = true, transfer = true, "stored", outdated))
        assertEquals("once", IdentityStep.Keep("none"), identityStep(enabled = true, encrypted = true, transfer = false, "none", outdated))

        val files = tmp.newFolder("phone")
        val source = BackupSource(files)
        assertEquals("the first run after the reset", PhoneIdentity.Outdated, source.identity("phone", wasReset = true))
        assertEquals("no ANDROID_ID is needed for it", PhoneIdentity.Outdated, source.identity(null, wasReset = true))
        // A reinstall whose restore failed, was postponed or never ran looks the same, but was not reset.
        assertEquals(PhoneIdentity.Unknown, source.identity("phone", wasReset = false))

        // One file of the pair alone is damage, not a phone without an identity.
        val home = File(files, "syncthing").apply { mkdirs() }
        for (name in listOf("cert.pem", "key.pem")) {
            val file = File(home, name).apply { writeText("damaged") }
            assertEquals(name, PhoneIdentity.Unknown, source.identity("phone", wasReset = true))
            file.delete()
        }

        // The new identity, before and after the status that Syncthing reports.
        File(home, "cert.pem").writeText(certificate)
        File(home, "key.pem").writeText("PRIVATE KEY")
        assertEquals(PhoneIdentity.Outdated, source.identity("phone", wasReset = true))
        assertEquals("not reset", PhoneIdentity.Unknown, source.identity("phone", wasReset = false))
        val status = File(files, "status.json")
        status.writeText("damaged")
        assertEquals("an unreadable status", PhoneIdentity.Unknown, source.identity("phone", wasReset = true))
        StatusCache(status).save(CachedStatus("", emptyList(), emptyList()))
        assertEquals("a status without an ID", PhoneIdentity.Outdated, source.identity("phone", wasReset = true))
        StatusCache(status).save(CachedStatus(certificateId, emptyList(), emptyList()))
        assertTrue(source.identity("phone", wasReset = true) is PhoneIdentity.Current)
    }

    /** Backup runs of one phone as the agent makes them; a run that [fails] keeps Android's old state. */
    @Test
    fun aResetEndsOnceTheNewIdentityIsBackedUp() {
        var files = tmp.newFolder("before the reset")
        var stored = "old identity"
        var wasReset = true
        fun run(encrypted: Boolean = true, transfer: Boolean = false, fails: Boolean = false): IdentityStep {
            val step = identityStep(enabled = true, encrypted, transfer, stored) { BackupSource(files).identity("phone", wasReset) }
            if (!fails) stored = step.state
            if (endsReset(step)) wasReset = false
            return step
        }
        fun clearStorage() { files = tmp.newFolder() }

        // Without a backup of the new identity the reset stands, also after another clear.
        phoneWithIdentity(files)
        run(transfer = true)
        assertTrue("a transfer", wasReset)
        run(encrypted = false, fails = true)
        assertTrue("no encryption", wasReset)
        clearStorage()
        assertEquals(IdentityStep.Delete, run())
        assertTrue(wasReset)

        // A failed run is made up for by the next one, and then clearing the storage is no reset.
        phoneWithIdentity(files)
        assertTrue(run(fails = true) is IdentityStep.Write)
        assertTrue(run() is IdentityStep.Write)
        assertFalse(wasReset)
        val copy = stored
        clearStorage()
        assertEquals(IdentityStep.Keep(copy), run())

        // The next reset counts again.
        wasReset = true
        assertEquals(IdentityStep.Delete, run())
    }

    @Test
    fun aRestoreThatIsNotAppliedKeepsTheStoredIdentity() {
        phoneWithIdentity(tmp.root)
        val document = checkNotNull(BackupSource(tmp.root).read())
        val files = tmp.newFolder("reinstalled")
        val source = BackupSource(files)
        for (secrets in listOf(null, BackupSecrets(DeviceIdentity(certificate, "PRIVATE KEY")))) {
            source.pending.write(document, localApplied = false, secrets)
            for (wasReset in listOf(false, true)) assertEquals(PhoneIdentity.Unknown, source.identity("phone", wasReset))
        }
        source.pending.write(document, localApplied = true)
        assertEquals(PhoneIdentity.Unknown, source.identity("phone", wasReset = true))
        File(files, BackupSource.RESTORE_FILE).writeText("damaged")
        assertEquals("an unreadable restore", PhoneIdentity.Unknown, source.identity("phone", wasReset = true))
    }
}
