package com.weighttrack.ui.scale

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.weighttrack.ble.ScaleConnection
import com.weighttrack.ble.ScaleConnectionEvent
import com.weighttrack.ble.ScaleDevice
import com.weighttrack.ble.ScaleKind
import com.weighttrack.ble.ScaleMatch
import com.weighttrack.ble.ScaleProblem
import com.weighttrack.ble.ScaleScanEvent
import com.weighttrack.ble.ScaleScanner
import com.weighttrack.core.model.EntrySource
import com.weighttrack.core.scale.AssembledReading
import com.weighttrack.core.scale.ScaleBroadcast
import com.weighttrack.core.scale.ScaleReading
import com.weighttrack.data.db.WeightTrackDatabase
import com.weighttrack.data.prefs.SettingsRepository
import com.weighttrack.data.repo.ProfileRepository
import com.weighttrack.data.repo.WeightRepository
import com.weighttrack.data.testSettingsRepository
import com.weighttrack.wear.NoWearBridge
import com.weighttrack.wear.WearSummaryBuilder
import com.weighttrack.widget.SurfaceUpdater
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.delay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.time.Instant
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The weigh-in, driven end to end with a fake scale.
 *
 * This exists because the first version of this screen never recorded anything at all and the
 * whole project still built, passed and installed. The reading arrives inside the scan
 * collector, and the code that followed cancelled that very collector and then suspended, so it
 * never reached its own next line. Nothing but running it catches that.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
class ScaleViewModelTest {

    private val context = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val dispatcher = StandardTestDispatcher()

    private lateinit var database: WeightTrackDatabase
    private lateinit var weightRepository: WeightRepository
    private lateinit var settingsRepository: SettingsRepository
    private lateinit var surfaceUpdater: SurfaceUpdater
    private lateinit var profiles: ProfileRepository

    // Replaying, so an event emitted a moment before the view model subscribes is not lost and
    // the test is about the view model rather than about scheduling.
    private val scanEvents = MutableSharedFlow<ScaleScanEvent>(replay = 16, extraBufferCapacity = 32)
    private val connectionEvents =
        MutableSharedFlow<ScaleConnectionEvent>(replay = 16, extraBufferCapacity = 32)
    private var scanProblem: ScaleProblem? = null
    private var connectedAddress: String? = null
    private var connectAttempts = 0

    /** What each attempt at connecting does, by its number. The shared flow unless a test says. */
    private var connectScript: (Int) -> Flow<ScaleConnectionEvent> = { connectionEvents }

    private val scanner = object : ScaleScanner {
        override fun problem(): ScaleProblem? = scanProblem
        override fun requiredPermissions(): List<String> = listOf("android.permission.BLUETOOTH_SCAN")
        override fun scan(): Flow<ScaleScanEvent> = scanEvents
    }

    private val connection = object : ScaleConnection {
        override fun connect(device: ScaleDevice): Flow<ScaleConnectionEvent> {
            connectedAddress = device.address
            connectAttempts++
            return connectScript(connectAttempts)
        }
    }

    private val broadcastScale = ScaleDevice("AA:BB:CC:DD:EE:FF", "MIBFS", ScaleKind.BROADCAST)
    private val standardScale = ScaleDevice("11:22:33:44:55:66", "Weigh", ScaleKind.STANDARD_SERVICE)

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        database = Room.inMemoryDatabaseBuilder(context, WeightTrackDatabase::class.java)
            .allowMainThreadQueries()
            // Room dispatches suspending queries to its own executor, which is a real thread
            // pool and therefore invisible to the test scheduler. Advancing time would return
            // while the view model was still waiting on its first read.
            .setQueryExecutor(dispatcher.asExecutor())
            .setTransactionExecutor(dispatcher.asExecutor())
            .build()
        settingsRepository = testSettingsRepository()
        profiles = ProfileRepository(
            database.profileDao(),
            settingsRepository,
            com.weighttrack.data.repo.DeletionRecorder(database, database.deletionDao(), database.syncDao()),
            database.weightEntryDao(),
        )
        weightRepository = WeightRepository(database.weightEntryDao(), profiles, com.weighttrack.data.repo.DeletionRecorder(database, database.deletionDao(), database.syncDao()))
        surfaceUpdater = SurfaceUpdater(
            context = context,
            wearBridge = NoWearBridge(),
            wearSummaryBuilder = WearSummaryBuilder(
                weightRepository = weightRepository,
                goalRepository = com.weighttrack.data.repo.GoalRepository(
                    database.goalDao(),
                    profiles,
                    com.weighttrack.data.repo.DeletionRecorder(database, database.deletionDao(), database.syncDao()),
                ),
                settingsRepository = settingsRepository,
            ),
        )
    }

    @After
    fun tearDown() {
        database.close()
        Dispatchers.resetMain()
    }

    private fun viewModel() = ScaleViewModel(
        scanner = scanner,
        connection = connection,
        weightRepository = weightRepository,
        profileRepository = profiles,
        settingsRepository = settingsRepository,
        surfaceUpdater = surfaceUpdater,
        haptics = haptics,
    )

    /** Counts the buzzes rather than making them, so "once" is something a test can say. */
    private class CountingHaptics : Haptics {
        var buzzes = 0
        override fun weighInLanded() { buzzes++ }
    }

    private val haptics = CountingHaptics()
    private fun broadcast(grams: Int, stabilized: Boolean = true) = ScaleScanEvent.Broadcast(
        device = broadcastScale,
        broadcast = ScaleBroadcast(
            reading = ScaleReading(grams = grams),
            stabilized = stabilized,
            weightRemoved = false,
        ),
    )

    @Test
    fun `a settled broadcast is recorded`() = runTest(dispatcher) {
        val viewModel = viewModel()
        advanceUntilIdle()

        scanEvents.emit(broadcast(82_500))
        advanceUntilIdle()

        assertThat(viewModel.state.value.reading?.grams).isEqualTo(82_500)
        assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.SAVED)
        val entry = weightRepository.latest()!!
        assertThat(entry.grams).isEqualTo(82_500)
        assertThat(entry.source).isEqualTo(EntrySource.SCALE)
        // The scale is remembered so the next weigh-in does not start with a hunt.
        assertThat(settingsRepository.settings.first().scaleAddress)
            .isEqualTo(broadcastScale.address)
    }

    @Test
    fun `a reading the app throws away does not buzz`() = runTest(dispatcher) {
        val viewModel = viewModel()
        advanceUntilIdle()

        // A cat, a bag, or the scale glitching. Nothing is filed, so nothing should be felt:
        // a buzz teaches somebody that a weigh-in was saved.
        scanEvents.emit(broadcast(4_000))
        advanceUntilIdle()

        assertThat(viewModel.state.value.reading).isNull()
        assertThat(haptics.buzzes).isEqualTo(0)
    }

    @Test
    fun `a rejected frame before the real one still leaves one buzz`() = runTest(dispatcher) {
        val viewModel = viewModel()
        advanceUntilIdle()

        // Cat off, person on. One weigh-in, however many frames it took to get there.
        scanEvents.emit(broadcast(4_000))
        scanEvents.emit(broadcast(82_500))
        advanceUntilIdle()

        assertThat(viewModel.state.value.reading?.grams).isEqualTo(82_500)
        assertThat(haptics.buzzes).isEqualTo(1)
    }
    @Test
    fun `the frame that settles buzzes, once`() = runTest(dispatcher) {
        val viewModel = viewModel()
        advanceUntilIdle()

        // Standing still. Nothing has been filed, so nothing should have been felt.
        scanEvents.emit(broadcast(82_100, stabilized = false))
        scanEvents.emit(broadcast(82_300, stabilized = false))
        advanceUntilIdle()
        assertThat(haptics.buzzes).isEqualTo(0)

        scanEvents.emit(broadcast(82_500))
        advanceUntilIdle()

        assertThat(viewModel.state.value.reading?.grams).isEqualTo(82_500)
        assertThat(haptics.buzzes).isEqualTo(1)
    }

    @Test
    fun `a scale that keeps broadcasting the same settled weight buzzes once`() =
        runTest(dispatcher) {
            val viewModel = viewModel()
            advanceUntilIdle()

            // What a broadcasting scale actually does: the same settled frame, over and over,
            // for as long as somebody stands on it.
            repeat(5) { scanEvents.emit(broadcast(82_500)) }
            advanceUntilIdle()

            assertThat(viewModel.state.value.reading?.grams).isEqualTo(82_500)
            assertThat(haptics.buzzes).isEqualTo(1)
        }

    @Test
    fun `the live number stops once the weight is filed`() = runTest(dispatcher) {
        val viewModel = viewModel()
        advanceUntilIdle()

        scanEvents.emit(broadcast(82_300, stabilized = false))
        advanceUntilIdle()
        assertThat(viewModel.state.value.liveGrams).isEqualTo(82_300)

        scanEvents.emit(broadcast(82_500))
        advanceUntilIdle()

        // The settled reading is what the screen shows now, and there is no live number left
        // underneath it to keep twitching.
        assertThat(viewModel.state.value.liveGrams).isNull()
        assertThat(viewModel.state.value.reading?.grams).isEqualTo(82_500)
    }

    @Test
    fun `a weight still settling is shown but not recorded`() = runTest(dispatcher) {
        val viewModel = viewModel()
        advanceUntilIdle()

        scanEvents.emit(broadcast(82_300, stabilized = false))
        advanceUntilIdle()

        assertThat(viewModel.state.value.liveGrams).isEqualTo(82_300)
        assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.WAITING_FOR_WEIGHT)
        assertThat(weightRepository.latest()).isNull()
    }

    @Test
    fun `a reading far from the last one waits to be confirmed`() = runTest(dispatcher) {
        weightRepository.add(grams = 82_500)
        val viewModel = viewModel()
        advanceUntilIdle()

        // Somebody else in the house steps on the same scale.
        scanEvents.emit(broadcast(62_000))
        advanceUntilIdle()

        assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.MEASURED)
        assertThat(viewModel.state.value.match).isEqualTo(ScaleMatch.OUT_OF_RANGE)
        assertThat(viewModel.state.value.needsConfirming).isTrue()
        assertThat(weightRepository.observeEntries().first()).hasSize(1)

        viewModel.save()
        advanceUntilIdle()

        assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.SAVED)
        assertThat(weightRepository.latest()!!.grams).isEqualTo(62_000)
    }

    @Test
    fun `two people too close to tell apart are asked about rather than guessed`() =
        runTest(dispatcher) {
            // An ordinary household: two adults within a kilogram of each other. Guessing puts
            // a step change in one trend and a hole in the other, and neither is visible.
            profiles.ensureDefault()
        val alice = profiles.observeAll().first().single().id
            val bob = profiles.add("Bob")
            profiles.setActive(alice)
            weightRepository.addFor(profileId = alice, grams = 80_400, timestamp = Instant.now())
            weightRepository.addFor(profileId = bob, grams = 80_900, timestamp = Instant.now())
            val viewModel = viewModel()
            advanceUntilIdle()

            scanEvents.emit(broadcast(80_000))
            advanceUntilIdle()

            assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.MEASURED)
            assertThat(viewModel.state.value.ambiguousProfiles.map { it.id })
                .containsExactly(alice, bob)
            // Nothing recorded while the question is on screen.
            assertThat(weightRepository.entriesFor(alice)).hasSize(1)
            assertThat(weightRepository.entriesFor(bob)).hasSize(1)
        }

    @Test
    fun `picking a person files it once, under them, and nobody else`() = runTest(dispatcher) {
        profiles.ensureDefault()
        val alice = profiles.observeAll().first().single().id
        val bob = profiles.add("Bob")
        profiles.setActive(alice)
        weightRepository.addFor(profileId = alice, grams = 80_400, timestamp = Instant.now())
        weightRepository.addFor(profileId = bob, grams = 80_900, timestamp = Instant.now())
        val viewModel = viewModel()
        advanceUntilIdle()
        scanEvents.emit(broadcast(80_000))
        advanceUntilIdle()

        viewModel.saveTo(bob)
        // A second tap on a picker that has not gone away yet must not record it twice.
        viewModel.saveTo(bob)
        advanceUntilIdle()

        assertThat(weightRepository.entriesFor(bob).map { it.grams })
            .containsExactly(80_900, 80_000)
        assertThat(weightRepository.entriesFor(alice)).hasSize(1)
        assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.SAVED)
        assertThat(viewModel.state.value.ambiguousProfiles).isEmpty()
    }

    @Test
    fun `the scale still shouting the same weight cannot file it twice`() = runTest(dispatcher) {
        profiles.ensureDefault()
        val alice = profiles.observeAll().first().single().id
        val bob = profiles.add("Bob")
        profiles.setActive(alice)
        weightRepository.addFor(profileId = alice, grams = 80_400, timestamp = Instant.now())
        weightRepository.addFor(profileId = bob, grams = 80_900, timestamp = Instant.now())
        val viewModel = viewModel()
        advanceUntilIdle()
        scanEvents.emit(broadcast(80_000))
        // Only far enough for the question to come up. The scan is still running, which is the
        // state a real scale is in for a second or so after somebody answers it.
        advanceTimeBy(100)

        viewModel.saveTo(bob)
        advanceTimeBy(100)
        // The same settled frame off the air again, and a tap that lands on it.
        scanEvents.emit(broadcast(80_000))
        advanceUntilIdle()
        viewModel.saveTo(bob)
        advanceUntilIdle()

        // One row, and no question back on screen about a weight that is already filed. The
        // second answer used to write a second row under a name of its own, which is not a
        // duplicate any deduplication would ever match.
        assertThat(weightRepository.entriesFor(bob).map { it.grams })
            .containsExactly(80_900, 80_000)
        assertThat(weightRepository.entriesFor(alice)).hasSize(1)
        assertThat(viewModel.state.value.ambiguousProfiles).isEmpty()
        assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.SAVED)
    }

    @Test
    fun `a clear nearest match is still filed without asking`() = runTest(dispatcher) {
        profiles.ensureDefault()
        val alice = profiles.observeAll().first().single().id
        val bob = profiles.add("Bob")
        profiles.setActive(alice)
        weightRepository.addFor(profileId = alice, grams = 80_400, timestamp = Instant.now())
        weightRepository.addFor(profileId = bob, grams = 92_000, timestamp = Instant.now())
        val viewModel = viewModel()
        advanceUntilIdle()

        scanEvents.emit(broadcast(80_000))
        advanceUntilIdle()

        // Ten kilograms apart is not a question, and asking one would make the feature a
        // dialogue instead of a scale.
        assertThat(viewModel.state.value.ambiguousProfiles).isEmpty()
        assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.SAVED)
    }

    @Test
    fun `saying it is not me records nothing and starts looking again`() = runTest(dispatcher) {
        weightRepository.add(grams = 82_500)
        val viewModel = viewModel()
        advanceUntilIdle()

        scanEvents.emit(broadcast(62_000))
        advanceUntilIdle()
        viewModel.discard()
        advanceUntilIdle()

        // The scale is still there and still talking, so the screen goes back to asking for a
        // weight rather than back to hunting for a scale.
        assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.WAITING_FOR_WEIGHT)
        assertThat(viewModel.state.value.reading).isNull()
        assertThat(weightRepository.observeEntries().first()).hasSize(1)

        // The scale is still broadcasting the same settled weight, which is what makes this
        // worth testing: without a memory of the refusal it comes straight back.
        scanEvents.emit(broadcast(62_000))
        advanceUntilIdle()
        assertThat(viewModel.state.value.reading).isNull()
        assertThat(weightRepository.observeEntries().first()).hasSize(1)

        // The person themselves steps on, and that is a different weight.
        scanEvents.emit(broadcast(82_400))
        advanceUntilIdle()
        assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.SAVED)
        assertThat(weightRepository.latest()!!.grams).isEqualTo(82_400)
    }

    @Test
    fun `a body composition arriving after the weight is stored with it`() = runTest(dispatcher) {
        val viewModel = viewModel()
        advanceUntilIdle()

        scanEvents.emit(ScaleScanEvent.Found(standardScale))
        advanceUntilIdle()
        viewModel.connectTo(standardScale)
        advanceUntilIdle()
        assertThat(connectedAddress).isEqualTo(standardScale.address)

        // The scale sends the weight, then the body fat a heartbeat later. Recording the moment
        // the weight lands would store the weigh-in with the composition missing.
        connectionEvents.emit(
            ScaleConnectionEvent.Measured(
                AssembledReading(ScaleReading(grams = 82_500), revisesPrevious = false),
            ),
        )
        advanceTimeBy(ScaleViewModel.SETTLE_MILLIS / 2)
        connectionEvents.emit(
            ScaleConnectionEvent.Measured(
                AssembledReading(
                    ScaleReading(grams = 82_500, bodyFatPercent = 21.2),
                    revisesPrevious = true,
                ),
            ),
        )
        advanceUntilIdle()

        assertThat(weightRepository.observeEntries().first()).hasSize(1)
        assertThat(weightRepository.latest()!!.bodyFatPercent!!).isWithin(1e-9).of(21.2)
    }

    @Test
    fun `a scale that hangs up after sending still gets its reading stored`() = runTest(dispatcher) {
        val viewModel = viewModel()
        advanceUntilIdle()
        viewModel.connectTo(standardScale)
        advanceUntilIdle()

        connectionEvents.emit(
            ScaleConnectionEvent.Measured(
                AssembledReading(ScaleReading(grams = 82_500), revisesPrevious = false),
            ),
        )
        connectionEvents.emit(ScaleConnectionEvent.Failed(ScaleProblem.CONNECTION_LOST))
        advanceUntilIdle()

        assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.SAVED)
        assertThat(weightRepository.latest()!!.grams).isEqualTo(82_500)
    }

    @Test
    fun `losing the connection before any weight is reported as a problem`() = runTest(dispatcher) {
        val viewModel = viewModel()
        advanceUntilIdle()
        viewModel.connectTo(standardScale)
        advanceUntilIdle()

        connectionEvents.emit(ScaleConnectionEvent.Failed(ScaleProblem.CONNECTION_LOST))
        advanceUntilIdle()

        assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.BLOCKED)
        assertThat(viewModel.state.value.problem).isEqualTo(ScaleProblem.CONNECTION_LOST)
    }

    private val neverCameUp = ScaleConnectionEvent.Failed(ScaleProblem.CONNECTION_LOST)

    private fun measured(grams: Int) = ScaleConnectionEvent.Measured(
        AssembledReading(ScaleReading(grams = grams), revisesPrevious = false),
    )

    @Test
    fun `a connection that never came up is tried again`() = runTest(dispatcher) {
        // Seen on a real radio: about one connect in ten fails to form at all, a fraction of a
        // second after it was asked for (GATT status 133), and asking again works. The first
        // one used to end the weigh-in with "the scale stopped talking".
        connectScript = { attempt -> if (attempt == 1) flowOf(neverCameUp) else connectionEvents }
        val viewModel = viewModel()
        advanceUntilIdle()

        viewModel.connectTo(standardScale)
        advanceUntilIdle()

        assertThat(connectAttempts).isEqualTo(2)
        assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.WAITING_FOR_WEIGHT)
        assertThat(viewModel.state.value.problem).isNull()

        connectionEvents.emit(ScaleConnectionEvent.Connected)
        connectionEvents.emit(measured(82_500))
        advanceUntilIdle()

        assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.SAVED)
        assertThat(weightRepository.latest()!!.grams).isEqualTo(82_500)
    }

    @Test
    fun `a scale that cannot be reached is given up on after three tries`() = runTest(dispatcher) {
        connectScript = { flowOf(neverCameUp) }
        val viewModel = viewModel()
        advanceUntilIdle()

        viewModel.connectTo(standardScale)
        advanceUntilIdle()

        assertThat(connectAttempts).isEqualTo(3)
        assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.BLOCKED)
        assertThat(viewModel.state.value.problem).isEqualTo(ScaleProblem.CONNECTION_LOST)
    }

    @Test
    fun `a connection that came up and then dropped is not tried again`() = runTest(dispatcher) {
        // The scale was reached and hung up. That is an answer from the scale, not a link that
        // failed to form, and dialling it twice more only keeps somebody waiting.
        connectScript = { flowOf(ScaleConnectionEvent.Connected, neverCameUp) }
        val viewModel = viewModel()
        advanceUntilIdle()

        viewModel.connectTo(standardScale)
        advanceUntilIdle()

        assertThat(connectAttempts).isEqualTo(1)
        assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.BLOCKED)
        assertThat(viewModel.state.value.problem).isEqualTo(ScaleProblem.CONNECTION_LOST)
    }

    @Test
    fun `a scale that takes half a minute to fail is not tried again`() = runTest(dispatcher) {
        // A scale that has gone back to sleep fails slowly: Android waits thirty seconds for it
        // before giving up. Three of those in a row is a minute and a half of spinner.
        connectScript = {
            flow {
                delay(30_000)
                emit(neverCameUp)
            }
        }
        val viewModel = viewModel()
        advanceUntilIdle()

        viewModel.connectTo(standardScale)
        advanceUntilIdle()

        assertThat(connectAttempts).isEqualTo(1)
        assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.BLOCKED)
    }

    @Test
    fun `trying again after a failed connection reaches the remembered scale`() =
        runTest(dispatcher) {
            settingsRepository.setScale(standardScale.address, standardScale.name)
            var reachable = false
            connectScript = { if (reachable) connectionEvents else flowOf(neverCameUp) }
            val viewModel = viewModel()
            advanceUntilIdle()
            scanEvents.emit(ScaleScanEvent.Found(standardScale))
            advanceUntilIdle()
            assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.BLOCKED)
            val failed = connectAttempts

            // The scale is still on the air. "Try again" used to search for ever, because the
            // scale that had just failed was still held as the one connected to, which kept it
            // out of the list and stopped it being connected to on sight.
            reachable = true
            viewModel.start()
            advanceUntilIdle()

            assertThat(connectAttempts).isEqualTo(failed + 1)
            assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.WAITING_FOR_WEIGHT)
        }

    @Test
    fun `a scale that failed is offered again rather than hidden`() = runTest(dispatcher) {
        connectScript = { flowOf(neverCameUp) }
        val viewModel = viewModel()
        advanceUntilIdle()
        scanEvents.emit(ScaleScanEvent.Found(standardScale))
        advanceUntilIdle()
        viewModel.connectTo(standardScale)
        advanceUntilIdle()
        assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.BLOCKED)

        viewModel.start()
        advanceUntilIdle()

        // The list leaves out whichever scale is connected, so one that is not has to say so.
        assertThat(viewModel.state.value.devices).contains(standardScale)
        assertThat(viewModel.state.value.connectedTo).isNull()
    }

    @Test
    fun `a scale that failed is left alone until somebody asks`() = runTest(dispatcher) {
        settingsRepository.setScale(standardScale.address, standardScale.name)
        connectScript = { flowOf(neverCameUp) }
        val viewModel = viewModel()
        advanceUntilIdle()
        scanEvents.emit(ScaleScanEvent.Found(standardScale))
        advanceUntilIdle()
        assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.BLOCKED)
        val failed = connectAttempts

        // It goes on advertising, and each of those is another sighting of the remembered scale.
        scanEvents.emit(ScaleScanEvent.Found(standardScale))
        scanEvents.emit(ScaleScanEvent.Found(standardScale))
        advanceUntilIdle()

        assertThat(connectAttempts).isEqualTo(failed)
        assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.BLOCKED)
        assertThat(viewModel.state.value.problem).isEqualTo(ScaleProblem.CONNECTION_LOST)
    }

    @Test
    fun `Bluetooth going off mid weigh-in says so, and trying again once it is back works`() =
        runTest(dispatcher) {
            settingsRepository.setScale(standardScale.address, standardScale.name)
            val afterwards = MutableSharedFlow<ScaleConnectionEvent>(replay = 16)
            connectScript = { attempt ->
                if (attempt == 1) {
                    flowOf(ScaleConnectionEvent.Failed(ScaleProblem.BLUETOOTH_OFF))
                } else {
                    afterwards
                }
            }
            val viewModel = viewModel()
            advanceUntilIdle()
            scanEvents.emit(ScaleScanEvent.Found(standardScale))
            scanEvents.emit(ScaleScanEvent.Failed(ScaleProblem.BLUETOOTH_OFF))
            advanceUntilIdle()

            // Nothing to retry: another attempt with the radio off is the same answer again.
            assertThat(connectAttempts).isEqualTo(1)
            assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.BLOCKED)
            assertThat(viewModel.state.value.problem).isEqualTo(ScaleProblem.BLUETOOTH_OFF)
            assertThat(viewModel.state.value.connectedTo).isNull()

            // Bluetooth back on, the scale still advertising, and "Try again".
            scanEvents.resetReplayCache()
            scanEvents.emit(ScaleScanEvent.Found(standardScale))
            viewModel.start()
            advanceUntilIdle()
            afterwards.emit(ScaleConnectionEvent.Connected)
            afterwards.emit(measured(82_500))
            advanceUntilIdle()

            assertThat(connectAttempts).isEqualTo(2)
            assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.SAVED)
            assertThat(weightRepository.latest()!!.grams).isEqualTo(82_500)
        }

    @Test
    fun `Bluetooth going off clears the scales nearby`() = runTest(dispatcher) {
        val viewModel = viewModel()
        advanceUntilIdle()
        scanEvents.emit(ScaleScanEvent.Found(standardScale))
        advanceUntilIdle()
        assertThat(viewModel.state.value.devices).containsExactly(standardScale)

        scanEvents.emit(ScaleScanEvent.Failed(ScaleProblem.BLUETOOTH_OFF))
        advanceUntilIdle()

        // Every "Use this one" left under the Bluetooth message could only fail.
        assertThat(viewModel.state.value.problem).isEqualTo(ScaleProblem.BLUETOOTH_OFF)
        assertThat(viewModel.state.value.devices).isEmpty()
    }

    @Test
    fun `a connection lost to Bluetooth going off clears the scales nearby`() =
        runTest(dispatcher) {
            val other = ScaleDevice("22:33:44:55:66:77", "Other", ScaleKind.STANDARD_SERVICE)
            connectScript = { flowOf(ScaleConnectionEvent.Failed(ScaleProblem.BLUETOOTH_OFF)) }
            val viewModel = viewModel()
            advanceUntilIdle()
            scanEvents.emit(ScaleScanEvent.Found(standardScale))
            scanEvents.emit(ScaleScanEvent.Found(other))
            advanceUntilIdle()

            viewModel.connectTo(standardScale)
            advanceUntilIdle()

            assertThat(viewModel.state.value.problem).isEqualTo(ScaleProblem.BLUETOOTH_OFF)
            assertThat(viewModel.state.value.devices).isEmpty()
        }

    @Test
    fun `a scan that fails for another reason keeps the scales nearby`() = runTest(dispatcher) {
        val viewModel = viewModel()
        advanceUntilIdle()
        scanEvents.emit(ScaleScanEvent.Found(standardScale))
        scanEvents.emit(ScaleScanEvent.Failed(ScaleProblem.SCAN_FAILED))
        advanceUntilIdle()

        // The radio is still on, so a scale already seen can still be picked.
        assertThat(viewModel.state.value.problem).isEqualTo(ScaleProblem.SCAN_FAILED)
        assertThat(viewModel.state.value.devices).containsExactly(standardScale)
    }

    @Test
    fun `a question on screen outlives Bluetooth going off`() = runTest(dispatcher) {
        profiles.ensureDefault()
        val alice = profiles.observeAll().first().single().id
        val bob = profiles.add("Bob")
        profiles.setActive(alice)
        weightRepository.addFor(profileId = alice, grams = 80_400, timestamp = Instant.now())
        weightRepository.addFor(profileId = bob, grams = 80_900, timestamp = Instant.now())
        val viewModel = viewModel()
        advanceUntilIdle()

        // Off in the moment the reading settles, while the search is still running.
        scanEvents.emit(broadcast(80_000))
        runCurrent()
        scanEvents.emit(ScaleScanEvent.Failed(ScaleProblem.BLUETOOTH_OFF))
        advanceUntilIdle()

        assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.MEASURED)
        assertThat(viewModel.state.value.ambiguousProfiles.map { it.id }).containsExactly(alice, bob)

        viewModel.saveTo(bob)
        advanceUntilIdle()

        assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.SAVED)
        assertThat(weightRepository.entriesFor(bob)).hasSize(2)
    }

    @Test
    fun `saying not me lets go of the scale it came from`() = runTest(dispatcher) {
        weightRepository.add(grams = 82_500)
        var collectors = 0
        connectScript = {
            flow {
                collectors++
                try {
                    emit(ScaleConnectionEvent.Connected)
                    emit(measured(62_000))
                    delay(Long.MAX_VALUE)
                } finally {
                    collectors--
                }
            }
        }
        val viewModel = viewModel()
        advanceUntilIdle()
        viewModel.connectTo(standardScale)
        // Not idle: the reading is on screen and has not settled, which is when the connection
        // is still open.
        dispatcher.scheduler.runCurrent()
        assertThat(viewModel.state.value.needsConfirming).isTrue()
        assertThat(collectors).isEqualTo(1)

        viewModel.discard()
        dispatcher.scheduler.runCurrent()

        assertThat(collectors).isEqualTo(0)
        assertThat(viewModel.state.value.connectedTo).isNull()
        assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.SEARCHING)
    }

    @Test
    fun `a search that finds nothing says so after a while`() = runTest(dispatcher) {
        val viewModel = viewModel()
        dispatcher.scheduler.runCurrent()
        assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.SEARCHING)
        assertThat(viewModel.state.value.nothingAnswered).isFalse()

        dispatcher.scheduler.advanceTimeBy(ScaleViewModel.SEARCH_QUIET_MILLIS - 1)
        dispatcher.scheduler.runCurrent()
        assertThat(viewModel.state.value.nothingAnswered).isFalse()

        dispatcher.scheduler.advanceTimeBy(1)
        dispatcher.scheduler.runCurrent()
        assertThat(viewModel.state.value.nothingAnswered).isTrue()

        // The moment a scale turns up there is something to pick, so the hint goes.
        scanEvents.emit(ScaleScanEvent.Found(standardScale))
        dispatcher.scheduler.runCurrent()
        assertThat(viewModel.state.value.nothingAnswered).isFalse()
    }

    @Test
    fun `trying again starts the wait for an answer over`() = runTest(dispatcher) {
        val viewModel = viewModel()
        advanceUntilIdle()
        assertThat(viewModel.state.value.nothingAnswered).isTrue()

        viewModel.start()
        dispatcher.scheduler.runCurrent()

        assertThat(viewModel.state.value.nothingAnswered).isFalse()
    }

    @Test
    fun `the number is printed unless somebody asked for it not to be`() = runTest(dispatcher) {
        val viewModel = viewModel()
        advanceUntilIdle()

        assertThat(viewModel.state.value.hideNumber).isFalse()
    }

    @Test
    fun `the weigh-in screen is told to keep the number to itself`() = runTest(dispatcher) {
        settingsRepository.setHideWeighInNumber(true)
        val viewModel = viewModel()
        advanceUntilIdle()

        assertThat(viewModel.state.value.hideNumber).isTrue()

        // Hidden is not skipped. The weigh-in is recorded exactly as it would be otherwise.
        scanEvents.emit(broadcast(82_600))
        advanceUntilIdle()
        assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.SAVED)
        assertThat(weightRepository.latest()!!.grams).isEqualTo(82_600)
    }

    @Test
    fun `the question goes once it has been answered`() = runTest(dispatcher) {
        weightRepository.add(grams = 82_500)
        val viewModel = viewModel()
        advanceUntilIdle()
        scanEvents.emit(broadcast(62_000))
        advanceUntilIdle()
        assertThat(viewModel.state.value.needsConfirming).isTrue()

        viewModel.save()
        advanceUntilIdle()

        // It used to stay on screen under "Saved" with both buttons live, and "Not me" there
        // threw nothing away: the weight was already in the log.
        assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.SAVED)
        assertThat(viewModel.state.value.needsConfirming).isFalse()
    }

    @Test
    fun `a missing permission stops the scan and says so`() = runTest(dispatcher) {
        scanProblem = ScaleProblem.PERMISSION_MISSING
        val viewModel = viewModel()
        advanceUntilIdle()

        assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.BLOCKED)
        assertThat(viewModel.state.value.problem).isEqualTo(ScaleProblem.PERMISSION_MISSING)
    }

    @Test
    fun `a weight no person has is ignored entirely`() = runTest(dispatcher) {
        val viewModel = viewModel()
        advanceUntilIdle()

        scanEvents.emit(broadcast(600))
        advanceUntilIdle()

        assertThat(viewModel.state.value.reading).isNull()
        assertThat(weightRepository.latest()).isNull()
    }

    @Test
    fun `a reading that looks like somebody else is offered to them and not recorded yet`() =
        runTest {
            profiles.ensureDefault()
            val me = profiles.activeId()
            weightRepository.add(grams = 82_500)
            val sam = profiles.add("Sam")
            weightRepository.add(grams = 64_000)
            profiles.setActive(me)
            val viewModel = viewModel()
            advanceUntilIdle()

            scanEvents.emit(broadcast(63_900))
            advanceUntilIdle()

            assertThat(viewModel.state.value.suggestedProfile?.id).isEqualTo(sam)
            // Nothing is recorded while the question is on screen.
            assertThat(weightRepository.observeEntries().first()).hasSize(1)
        }

    @Test
    fun `taking the offer records it for them without switching the app over`() = runTest {
        profiles.ensureDefault()
            val me = profiles.activeId()
            weightRepository.add(grams = 82_500)
            val sam = profiles.add("Sam")
            weightRepository.add(grams = 64_000)
            profiles.setActive(me)
        val viewModel = viewModel()
        advanceUntilIdle()
        scanEvents.emit(broadcast(63_900))
        advanceUntilIdle()

        viewModel.saveToSuggested()
        advanceUntilIdle()

        assertThat(weightRepository.latestFor(sam)!!.grams).isEqualTo(63_900)
        // Somebody weighing themselves has not asked to start looking at their partner's
        // history, and being left on it would send the next entry to the wrong person.
        assertThat(profiles.activeId()).isEqualTo(me)
        assertThat(viewModel.state.value.stage).isEqualTo(ScaleStage.SAVED)
        // The offer is answered, so it cannot be taken a second time.
        assertThat(viewModel.state.value.suggestedProfile).isNull()
    }

    @Test
    fun `saying it is mine answers the offer rather than leaving it on screen`() = runTest {
        profiles.ensureDefault()
        val me = profiles.activeId()
        weightRepository.add(grams = 82_500)
        profiles.add("Sam")
        weightRepository.add(grams = 64_000)
        profiles.setActive(me)
        val viewModel = viewModel()
        advanceUntilIdle()
        scanEvents.emit(broadcast(63_900))
        advanceUntilIdle()

        viewModel.save()
        advanceUntilIdle()

        assertThat(viewModel.state.value.suggestedProfile).isNull()
        assertThat(weightRepository.latestFor(me)!!.grams).isEqualTo(63_900)
    }

    @Test
    fun `discarding clears the offer as well as the reading`() = runTest {
        profiles.ensureDefault()
        val me = profiles.activeId()
        weightRepository.add(grams = 82_500)
        profiles.add("Sam")
        weightRepository.add(grams = 64_000)
        profiles.setActive(me)
        val viewModel = viewModel()
        advanceUntilIdle()
        scanEvents.emit(broadcast(63_900))
        advanceUntilIdle()

        viewModel.discard()
        advanceUntilIdle()

        // Left behind, the card sits there through the next search with no weight to save.
        assertThat(viewModel.state.value.suggestedProfile).isNull()
        assertThat(viewModel.state.value.reading).isNull()
    }
}
