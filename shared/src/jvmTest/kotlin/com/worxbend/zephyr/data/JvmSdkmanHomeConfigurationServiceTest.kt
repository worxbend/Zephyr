package com.worxbend.zephyr.data

import com.worxbend.zephyr.InMemoryPreferences
import com.worxbend.zephyr.logging.currentLogRedactor
import com.worxbend.zephyr.logging.registerLogSensitivePathsProvider
import com.worxbend.zephyr.testScratchDirectory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import java.awt.Component
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.prefs.BackingStoreException
import java.util.prefs.Preferences
import javax.swing.JFileChooser
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.deleteRecursively
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class JvmSdkmanHomeConfigurationServiceTest {
    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @Test
    fun validatesRequiredSdkmanStructureBeforePersisting() =
        runBlocking {
            val directory = testScratchDirectory("zephyr-sdkman-home")
            val preferences = InMemoryPreferences()
            try {
                val invalid = JvmSdkmanHomeConfigurationService(preferences) { directory }
                assertFalse(invalid.chooseAndSave()!!.success)
                assertEquals(null, invalid.configuredPath())

                directory.resolve("candidates").createDirectories()
                val result = invalid.chooseAndSave()!!

                assertTrue(result.success)
                assertEquals(directory.toAbsolutePath().normalize().toString(), invalid.configuredPath())
                invalid.clear()
                assertEquals(null, invalid.configuredPath())
            } finally {
                directory.deleteRecursively()
            }
        }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @Test
    fun rejectsSymlinkedBinInitScriptAndCandidatesDirectories() {
        val root = testScratchDirectory("zephyr-sdkman-symlink")
        try {
            val outside = root.resolve("outside").createDirectories()
            val outsideInit = outside.resolve("sdkman-init.sh").createFile()
            val outsideBin = outside.resolve("bin").createDirectories()
            outsideBin.resolve("sdkman-init.sh").createFile()
            val outsideCandidates = outside.resolve("candidates").createDirectories()

            // Case 1: symlinked bin/sdkman-init.sh
            val symlinkedInitHome = root.resolve("symlink-init").createDirectories()
            symlinkedInitHome.resolve("bin").createDirectories()
            Files.createSymbolicLink(symlinkedInitHome.resolve("bin/sdkman-init.sh"), outsideInit)
            symlinkedInitHome.resolve("candidates").createDirectories()
            assertNotNull(validateSdkmanHome(symlinkedInitHome), "Expected symlinked bin/sdkman-init.sh to be rejected")

            // Case 2: symlinked bin directory
            val symlinkedBinHome = root.resolve("symlink-bin").createDirectories()
            Files.createSymbolicLink(symlinkedBinHome.resolve("bin"), outsideBin)
            symlinkedBinHome.resolve("candidates").createDirectories()
            assertNotNull(validateSdkmanHome(symlinkedBinHome), "Expected symlinked bin directory to be rejected")

            // Case 3: symlinked candidates directory
            val symlinkedCandidatesHome = root.resolve("symlink-candidates").createDirectories()
            symlinkedCandidatesHome.resolve("bin").createDirectories()
            symlinkedCandidatesHome.resolve("bin/sdkman-init.sh").createFile()
            Files.createSymbolicLink(symlinkedCandidatesHome.resolve("candidates"), outsideCandidates)
            assertNotNull(validateSdkmanHome(symlinkedCandidatesHome), "Expected symlinked candidates directory to be rejected")

            // Case 4: symlinked src directory
            val outsideSrc = outside.resolve("src").createDirectories()
            val symlinkedSrcHome = root.resolve("symlink-src").createDirectories()
            symlinkedSrcHome.resolve("bin").createDirectories()
            symlinkedSrcHome.resolve("bin/sdkman-init.sh").createFile()
            symlinkedSrcHome.resolve("candidates").createDirectories()
            Files.createSymbolicLink(symlinkedSrcHome.resolve("src"), outsideSrc)
            assertNotNull(validateSdkmanHome(symlinkedSrcHome), "Expected symlinked src directory to be rejected")
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun ignoresInvalidPersistedAndEnvironmentSdkmanPaths() =
        runBlocking {
            val preferences = InMemoryPreferences()
            preferences.values["custom-sdkman-home"] = "invalid\u0000path"
            val service = JvmSdkmanHomeConfigurationService(preferences) { null }
            assertEquals(null, service.configuredPath())
            assertEquals(
                Path.of("/fallback/home", ".sdkman"),
                service.resolveHome(environmentSdkmanDir = "bad\u0000env", userHome = "/fallback/home"),
            )
        }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @Test
    fun rejectsNonDirectoryEntryAtSrc() {
        val root = testScratchDirectory("zephyr-sdkman-src-file")
        try {
            root.resolve("bin").createDirectories()
            root.resolve("bin/sdkman-init.sh").createFile()
            root.resolve("candidates").createDirectories()
            root.resolve("src").createFile()

            assertNotNull(validateSdkmanHome(root), "Expected regular file at src to be rejected")
        } finally {
            root.deleteRecursively()
        }
    }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @Test
    fun chooseAndSaveAndClearRollBackPreferencesOnFlushFailure() =
        runBlocking {
            val firstHome = testScratchDirectory("zephyr-sdkman-home-1")
            val secondHome = testScratchDirectory("zephyr-sdkman-home-2")
            try {
                listOf(firstHome, secondHome).forEach { dir ->
                    dir.resolve("bin").createDirectories()
                    dir.resolve("bin/sdkman-init.sh").createFile()
                    dir.resolve("candidates").createDirectories()
                }
                val preferences = InMemoryPreferences()

                // Previously absent key is removed if chooseAndSave flush fails.
                preferences.failOnFlush = 1
                val firstService = JvmSdkmanHomeConfigurationService(preferences) { firstHome }
                assertFailsWith<java.util.prefs.BackingStoreException> { firstService.chooseAndSave() }
                assertEquals(null, preferences.get("custom-sdkman-home", null))
                assertEquals(null, firstService.configuredPath())

                // Persist first home cleanly.
                preferences.failOnFlush = 0
                assertTrue(firstService.chooseAndSave()!!.success)
                val firstNormalized = firstHome.toAbsolutePath().normalize().toString()
                assertEquals(firstNormalized, firstService.configuredPath())

                // Failing chooseAndSave restores prior value and attaches rollback flush failure as suppressed.
                preferences.failFlush = true
                val secondService = JvmSdkmanHomeConfigurationService(preferences) { secondHome }
                val saveFailure = assertFailsWith<java.util.prefs.BackingStoreException> { secondService.chooseAndSave() }
                val saveSuppressed = generateSequence<Throwable>(saveFailure) { it.cause }.flatMap { it.suppressed.asSequence() }.toList()
                assertEquals(1, saveSuppressed.size)
                assertEquals(firstNormalized, secondService.configuredPath())

                // Failing clear restores prior value and attaches rollback flush failure as suppressed.
                val clearFailure = assertFailsWith<java.util.prefs.BackingStoreException> { secondService.clear() }
                val clearSuppressed =
                    generateSequence<Throwable>(clearFailure) { it.cause }.flatMap { it.suppressed.asSequence() }.toList()
                assertEquals(1, clearSuppressed.size)
                assertEquals(firstNormalized, secondService.configuredPath())
            } finally {
                firstHome.deleteRecursively()
                secondHome.deleteRecursively()
            }
        }

    @Test
    fun rejectsRelativeSdkmanHomeInValidationAndEnvironmentFallback() =
        runBlocking {
            val validationError = validateSdkmanHome(Path.of("relative/sdkman"))
            assertNotNull(validationError)
            assertTrue(validationError.contains("absolute", ignoreCase = true), validationError)

            val preferences = InMemoryPreferences()
            preferences.values["custom-sdkman-home"] = "relative/persisted-sdkman"
            val service = JvmSdkmanHomeConfigurationService(preferences) { null }

            assertEquals(null, service.configuredPath())
            assertEquals(
                Path.of("/fallback/home", ".sdkman"),
                service.resolveHome(environmentSdkmanDir = "relative/sdkman", userHome = "/fallback/home"),
            )
            assertEquals(
                Path.of("/fallback/home", ".sdkman"),
                service.resolveHome(environmentSdkmanDir = "./.sdkman", userHome = "/fallback/home"),
            )
            assertEquals(
                Path.of("/opt/sdkman"),
                service.resolveHome(environmentSdkmanDir = "/opt/tools/../sdkman", userHome = "/fallback/home"),
            )
        }

    @Test
    fun sdkmanDirectoryChooserShowsHiddenDirectoriesAndHandlesNullSelectionSafely() {
        val chooser = sdkmanDirectoryChooser()
        assertEquals("Choose SDKMAN home", chooser.dialogTitle)
        assertEquals(JFileChooser.DIRECTORIES_ONLY, chooser.fileSelectionMode)
        assertFalse(chooser.isAcceptAllFileFilterUsed)
        assertFalse(chooser.isFileHidingEnabled, "Hidden directories such as ~/.sdkman must be visible")

        val nullApproved =
            chooseSdkmanDirectory {
                object : JFileChooser() {
                    override fun showOpenDialog(parent: Component?): Int = APPROVE_OPTION

                    override fun getSelectedFile(): File? = null
                }
            }
        assertNull(nullApproved)

        val expected = Path.of("/tmp/.sdkman")
        val selectedApproved =
            chooseSdkmanDirectory {
                object : JFileChooser() {
                    override fun showOpenDialog(parent: Component?): Int = APPROVE_OPTION

                    override fun getSelectedFile(): File = expected.toFile()
                }
            }
        assertEquals(expected, selectedApproved)
    }

    @Test
    fun chooseAndSaveRejectsControlCharactersAndOversizedPaths() =
        runBlocking {
            val preferences = InMemoryPreferences()

            val controlPaths =
                listOf(
                    Path.of("/tmp/sdkman\nline"),
                    Path.of("/tmp/sdkman\rline"),
                    Path.of("/tmp/sdkman\u007Fdir"),
                )
            controlPaths.forEach { badPath ->
                val service = JvmSdkmanHomeConfigurationService(preferences, chooseDirectory = { badPath })
                val result = assertNotNull(service.chooseAndSave())
                assertFalse(result.success, "Expected control-character path to be rejected")
                assertTrue(result.message.contains("control", ignoreCase = true), result.message)
                assertNull(service.configuredPath())
            }

            val oversizedSegments = List(100) { "segment-${"a".repeat(90)}" }
            val oversizedPath = Path.of("/", *oversizedSegments.toTypedArray())
            assertTrue(oversizedPath.toString().length > Preferences.MAX_VALUE_LENGTH)
            val oversizedService = JvmSdkmanHomeConfigurationService(preferences, chooseDirectory = { oversizedPath })
            val oversizedResult = assertNotNull(oversizedService.chooseAndSave())
            assertFalse(oversizedResult.success, "Expected path exceeding Preferences.MAX_VALUE_LENGTH to be rejected")
            assertNull(oversizedService.configuredPath())
            assertTrue(preferences.values.isEmpty())
        }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @Test
    fun chooseAndSaveKeepsDirectoryChooserOutsideMutexAndSerializesPreferenceSections() =
        runBlocking {
            val directory = testScratchDirectory("zephyr-sdkman-mutex-")
            try {
                directory.resolve("candidates").createDirectories()
                val preferences = InMemoryPreferences()
                val backingLock = Mutex()
                val watchLockRequests = AtomicBoolean(false)
                val lockRequestedAfterChooser = CompletableDeferred<Unit>()
                val lock =
                    object : Mutex by backingLock {
                        override suspend fun lock(owner: Any?) {
                            if (watchLockRequests.get()) {
                                lockRequestedAfterChooser.complete(Unit)
                            }
                            backingLock.lock(owner)
                        }
                    }
                val chooserEntered = CompletableDeferred<Unit>()
                val releaseChooser = CompletableDeferred<Unit>()
                val service =
                    JvmSdkmanHomeConfigurationService(
                        preferences = preferences,
                        chooseDirectory = {
                            chooserEntered.complete(Unit)
                            runBlocking { releaseChooser.await() }
                            directory
                        },
                        lock = lock,
                    )

                val saveJob = async { service.chooseAndSave() }
                withTimeout(5.seconds) { chooserEntered.await() }

                // Lock must NOT be held while the directory chooser is open.
                assertFalse(lock.isLocked)
                assertNull(withTimeout(5.seconds) { service.configuredPath() })
                assertTrue(withTimeout(5.seconds) { service.clear() }.success)

                // Holding the lock deterministically blocks the preference persistence critical section until released.
                lock.lock()
                try {
                    watchLockRequests.set(true)
                    releaseChooser.complete(Unit)
                    withTimeout(5.seconds) { lockRequestedAfterChooser.await() }
                    assertTrue(preferences.values.isEmpty(), "Preferences must not be mutated before acquiring lock")
                    assertFalse(saveJob.isCompleted)
                } finally {
                    lock.unlock()
                }

                val saved = assertNotNull(withTimeout(5.seconds) { saveJob.await() })
                assertTrue(saved.success)
                assertEquals(directory.toAbsolutePath().normalize().toString(), service.configuredPath())
            } finally {
                directory.deleteRecursively()
            }
        }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @Test
    fun resolveHomeNeverObservesUncommittedPreRollbackPreferenceWrites() =
        runBlocking {
            val firstHome = testScratchDirectory("zephyr-sdkman-committed-1-")
            val secondHome = testScratchDirectory("zephyr-sdkman-committed-2-")
            try {
                listOf(firstHome, secondHome).forEach { dir ->
                    dir.resolve("candidates").createDirectories()
                }
                val firstNormalized = firstHome.toAbsolutePath().normalize()
                val secondNormalized = secondHome.toAbsolutePath().normalize()

                val interceptNextFlush = AtomicBoolean(false)
                var flushEntered = CompletableDeferred<Unit>()
                var releaseFlush = CompletableDeferred<Unit>()
                lateinit var preferences: InMemoryPreferences
                var lastSeenFlush = 0
                preferences =
                    InMemoryPreferences(
                        failure = {
                            if (preferences.flushCalls != lastSeenFlush) {
                                lastSeenFlush = preferences.flushCalls
                                if (interceptNextFlush.compareAndSet(true, false)) {
                                    flushEntered.complete(Unit)
                                    runBlocking { releaseFlush.await() }
                                    throw BackingStoreException("simulated uncommitted flush failure")
                                }
                            }
                        },
                    )

                var chosenHome: Path = firstHome
                val service = JvmSdkmanHomeConfigurationService(preferences, chooseDirectory = { chosenHome })
                assertTrue(service.chooseAndSave()!!.success)
                assertEquals(firstNormalized, service.resolveHome(environmentSdkmanDir = null, userHome = "/fallback/home"))

                // While chooseAndSave flush is in flight (preferences already hold secondHome), resolveHome must still see firstHome.
                chosenHome = secondHome
                interceptNextFlush.set(true)
                val saveJob = async { runCatching { service.chooseAndSave() } }
                withTimeout(5.seconds) { flushEntered.await() }
                assertEquals(secondNormalized.toString(), preferences.values["custom-sdkman-home"])
                assertEquals(
                    firstNormalized,
                    service.resolveHome(environmentSdkmanDir = null, userHome = "/fallback/home"),
                    "resolveHome must not observe uncommitted chooseAndSave write before flush succeeds",
                )
                releaseFlush.complete(Unit)
                assertFailsWith<BackingStoreException> { saveJob.await().getOrThrow() }
                assertEquals(firstNormalized, service.resolveHome(environmentSdkmanDir = null, userHome = "/fallback/home"))

                // While clear flush is in flight (preferences key already removed), resolveHome must still see firstHome.
                flushEntered = CompletableDeferred()
                releaseFlush = CompletableDeferred()
                interceptNextFlush.set(true)
                val clearJob = async { runCatching { service.clear() } }
                withTimeout(5.seconds) { flushEntered.await() }
                assertNull(preferences.values["custom-sdkman-home"])
                assertEquals(
                    firstNormalized,
                    service.resolveHome(environmentSdkmanDir = null, userHome = "/fallback/home"),
                    "resolveHome must not observe uncommitted clear before flush succeeds",
                )
                releaseFlush.complete(Unit)
                assertFailsWith<BackingStoreException> { clearJob.await().getOrThrow() }
                assertEquals(firstNormalized, service.resolveHome(environmentSdkmanDir = null, userHome = "/fallback/home"))
            } finally {
                firstHome.deleteRecursively()
                secondHome.deleteRecursively()
            }
        }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @Test
    fun repositoryPinsStartupSessionHomeWhileRedactionCoversBothSessionAndNewlyCommittedHome() =
        runBlocking {
            val initialHome = testScratchDirectory("zephyr-sdkman-session-a-")
            val updatedHome = testScratchDirectory("zephyr-sdkman-session-b-")
            try {
                listOf(initialHome, updatedHome).forEach { dir ->
                    dir.resolve("bin").createDirectories()
                    dir.resolve("bin/sdkman-init.sh").createFile()
                    dir.resolve("candidates").createDirectories()
                }
                val initialNormalized = initialHome.toAbsolutePath().normalize().toString()
                val updatedNormalized = updatedHome.toAbsolutePath().normalize().toString()

                val preferences = InMemoryPreferences()
                preferences.values["custom-sdkman-home"] = initialNormalized
                val service = JvmSdkmanHomeConfigurationService(preferences, chooseDirectory = { updatedHome })
                configureSensitiveLogPaths(service)
                try {
                    val repository =
                        createSdkmanRepository(
                            proxyEnvironmentProvider = ProxyEnvironmentProvider { emptyMap() },
                            sdkmanHomePathResolver = service,
                        )
                    assertEquals(initialNormalized, repository.detect().home)

                    // Mid-session edit commits updatedHome, but active session repository stays pinned to initialHome.
                    val saved = assertNotNull(service.chooseAndSave())
                    assertTrue(saved.success)
                    assertEquals(updatedNormalized, service.configuredPath())
                    assertEquals(initialNormalized, repository.detect().home)

                    // Both defaultSensitiveExportPaths and log redactor must redact BOTH initialHome and updatedHome.
                    val exportPaths = defaultSensitiveExportPaths(service)
                    assertTrue(initialNormalized in exportPaths, "Missing startup-pinned session home in $exportPaths")
                    assertTrue(updatedNormalized in exportPaths, "Missing newly committed custom home in $exportPaths")

                    val logRedactor = currentLogRedactor()
                    val redacted = logRedactor.redact("session=$initialNormalized/tmp next=$updatedNormalized/tmp")
                    assertFalse(redacted.contains(initialNormalized), redacted)
                    assertFalse(redacted.contains(updatedNormalized), redacted)
                    assertTrue(redacted.contains("<redacted-path>"), redacted)
                } finally {
                    registerLogSensitivePathsProvider(null)
                }
            } finally {
                initialHome.deleteRecursively()
                updatedHome.deleteRecursively()
            }
        }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @Test
    fun retainsAllObservedAndCommittedCustomHomesAcrossMultiSwitchAndClearSession() =
        runBlocking {
            val homeA = testScratchDirectory("zephyr-sdkman-multi-a-")
            val homeB = testScratchDirectory("zephyr-sdkman-multi-b-")
            val homeC = testScratchDirectory("zephyr-sdkman-multi-c-")
            val homeD = testScratchDirectory("zephyr-sdkman-multi-d-")
            try {
                listOf(homeA, homeB, homeC, homeD).forEach { dir ->
                    dir.resolve("candidates").createDirectories()
                }
                val pathA = homeA.toAbsolutePath().normalize().toString()
                val pathB = homeB.toAbsolutePath().normalize().toString()
                val pathC = homeC.toAbsolutePath().normalize().toString()
                val pathD = homeD.toAbsolutePath().normalize().toString()

                val preferences = InMemoryPreferences()
                preferences.values["custom-sdkman-home"] = pathA
                var nextChoice: Path = homeB
                val service = JvmSdkmanHomeConfigurationService(preferences, chooseDirectory = { nextChoice })
                configureSensitiveLogPaths(service)
                try {
                    assertEquals(listOf(pathA), service.sensitiveConfiguredHomes())
                    // Prime cached log redactor before switches.
                    currentLogRedactor()

                    // Switch A -> B -> C -> clear, then observe external D via configuredPath().
                    assertTrue(assertNotNull(service.chooseAndSave()).success)
                    nextChoice = homeC
                    assertTrue(assertNotNull(service.chooseAndSave()).success)
                    assertTrue(service.clear().success)
                    assertNull(service.configuredPath())

                    preferences.values["custom-sdkman-home"] = pathD
                    assertEquals(pathD, service.configuredPath())

                    val retained = service.sensitiveConfiguredHomes()
                    listOf(pathA, pathB, pathC, pathD).forEach { expected ->
                        assertTrue(expected in retained, "Missing $expected in $retained")
                    }

                    val exportPaths = defaultSensitiveExportPaths(service)
                    listOf(pathA, pathB, pathC, pathD).forEach { expected ->
                        assertTrue(expected in exportPaths, "Missing $expected in export paths $exportPaths")
                    }

                    // Log redactor must have been invalidated for the newly observed pathD and redact all session paths.
                    val redacted = currentLogRedactor().redact("a=$pathA/x b=$pathB/x c=$pathC/x d=$pathD/x")
                    listOf(pathA, pathB, pathC, pathD).forEach { expected ->
                        assertFalse(redacted.contains(expected), "Leaked $expected in: $redacted")
                    }
                    assertTrue(redacted.contains("<redacted-path>"), redacted)
                } finally {
                    registerLogSensitivePathsProvider(null)
                }
            } finally {
                homeA.deleteRecursively()
                homeB.deleteRecursively()
                homeC.deleteRecursively()
                homeD.deleteRecursively()
            }
        }

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @Test
    fun chooseAndSaveRetainsExternallyPersistedPriorHomeForRedaction() =
        runBlocking {
            val initialHome = testScratchDirectory("zephyr-sdkman-ext-init-")
            val externalHome = testScratchDirectory("zephyr-sdkman-ext-prev-")
            val selectedHome = testScratchDirectory("zephyr-sdkman-ext-next-")
            try {
                listOf(initialHome, externalHome, selectedHome).forEach { dir ->
                    dir.resolve("candidates").createDirectories()
                }
                val initialPath = initialHome.toAbsolutePath().normalize().toString()
                val externalPath = externalHome.toAbsolutePath().normalize().toString()
                val selectedPath = selectedHome.toAbsolutePath().normalize().toString()

                val preferences = InMemoryPreferences()
                preferences.values["custom-sdkman-home"] = initialPath
                val service = JvmSdkmanHomeConfigurationService(preferences, chooseDirectory = { selectedHome })
                configureSensitiveLogPaths(service)
                try {
                    // Prime log redactor before an external writer updates preferences.
                    currentLogRedactor()

                    // Externally persisted home replaces preference without calling configuredPath().
                    preferences.values["custom-sdkman-home"] = externalPath

                    val result = assertNotNull(service.chooseAndSave())
                    assertTrue(result.success)
                    assertEquals(selectedPath, result.path)

                    val retained = service.sensitiveConfiguredHomes()
                    listOf(initialPath, externalPath, selectedPath).forEach { expected ->
                        assertTrue(expected in retained, "Missing $expected in $retained")
                    }

                    val exportPaths = defaultSensitiveExportPaths(service)
                    listOf(initialPath, externalPath, selectedPath).forEach { expected ->
                        assertTrue(expected in exportPaths, "Missing $expected in export paths $exportPaths")
                    }

                    val redacted = currentLogRedactor().redact("init=$initialPath/a ext=$externalPath/b next=$selectedPath/c")
                    listOf(initialPath, externalPath, selectedPath).forEach { expected ->
                        assertFalse(redacted.contains(expected), "Leaked $expected in: $redacted")
                    }
                    assertTrue(redacted.contains("<redacted-path>"), redacted)
                } finally {
                    registerLogSensitivePathsProvider(null)
                }
            } finally {
                initialHome.deleteRecursively()
                externalHome.deleteRecursively()
                selectedHome.deleteRecursively()
            }
        }
}
