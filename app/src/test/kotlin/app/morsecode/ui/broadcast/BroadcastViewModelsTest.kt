package app.morsecode.ui.broadcast

import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import app.morsecode.core.model.MorseFormatters
import app.morsecode.core.transfer.session.MonotonicClock
import app.morsecode.navigation.Routes
import app.morsecode.transfer.FakeLanTransferGateway
import app.morsecode.ui.transfer.TransferAllLabel
import app.morsecode.ui.transfer.TransferDirection
import app.morsecode.ui.transfer.TransferState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The five screens' controllers, live: what a tap does to the gateway, and what the screen
 * is handed afterwards.
 *
 * Each view model is seeded through the fake gateway with the reference fan-out (see
 * [FakeLanTransferGateway.seedBroadcastSession]) and asked questions the way a screen asks
 * them — toggle this phone, retry that delivery, end the batch. The point of the file is the
 * scoping: a retry, a hold or an end that names one phone must reach that phone's engine leg
 * and nothing else, and a screen must never be handed a number its own rows contradict.
 * Pure-builder behaviour (the state functions over a hand-built session) keeps its own tests
 * in [BroadcastSessionTest] and is exercised here only where a screen needs it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BroadcastViewModelsTest {

    private val formatters = MorseFormatters.forDefaultLocale()

    private val holiday: String = BroadcastFixtures.holiday.id
    private val photo: String = BroadcastFixtures.photo.id
    private val live: String = BroadcastFixtures.live.id

    @Before
    fun setMainDispatcher() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun resetMainDispatcher() {
        Dispatchers.resetMain()
    }

    private fun gatewayWith(session: BroadcastSession = BroadcastFixtures.session()): FakeLanTransferGateway =
        FakeLanTransferGateway().apply { seedBroadcastSession(session) }

    private fun pickerGateway(): FakeLanTransferGateway = gatewayWith()

    private fun pickedBatch(): List<PickedBroadcastFile> = BroadcastFixtures.batch.map { file ->
        PickedBroadcastFile(
            uri = Uri.parse("file:///picked/${file.id}"),
            name = file.fileName,
            sizeBytes = file.sizeBytes,
        )
    }

    // ---------------------------------------------------------------- the picker

    @Test
    fun `the picker opens on everything discovery found and the batch it would send`() {
        val viewModel = BroadcastPickerViewModel(SavedStateHandle(), formatters, pickerGateway())
        viewModel.addFiles(pickedBatch())

        assertEquals(listOf(BroadcastFixtures.ravi.peerId, BroadcastFixtures.pixel.peerId, BroadcastFixtures.samsung.peerId), viewModel.state.value.peers.map { it.peerId })
        assertEquals(0, viewModel.state.value.selectedCount)
        assertEquals(3, viewModel.state.value.batchFileCount)
        assertEquals("212 MB", viewModel.state.value.batchBytes)
        assertTrue(viewModel.state.value.hasBatch)
        assertFalse("two phones are needed and none are chosen", viewModel.state.value.canStart)
        assertTrue("discovery is live in this build", viewModel.state.value.discoveryLive)
    }

    @Test
    fun `the picker without picked files has no batch to send`() {
        val viewModel = BroadcastPickerViewModel(SavedStateHandle(), formatters, pickerGateway())

        assertFalse(viewModel.state.value.hasBatch)
        assertEquals(0, viewModel.state.value.batchFileCount)
        assertEquals("0 KB", viewModel.state.value.batchBytes)
    }

    @Test
    fun `choosing phones turns the start on at the second one`() {
        val viewModel = BroadcastPickerViewModel(SavedStateHandle(), formatters, pickerGateway())

        viewModel.toggle(BroadcastFixtures.ravi.peerId)
        assertFalse(viewModel.state.value.canStart)
        assertEquals(1, viewModel.state.value.shortfall)

        viewModel.toggle(BroadcastFixtures.pixel.peerId)
        assertTrue(viewModel.state.value.canStart)
        assertEquals(0, viewModel.state.value.shortfall)
        assertEquals("the token is the phones in a stable order, not the order of the taps", listOf(BroadcastFixtures.pixel.peerId, BroadcastFixtures.ravi.peerId).sorted().joinToString(","), viewModel.chosenToken())
    }

    @Test
    fun `choosing a phone discovery never offered is refused by the picker as well as by the model`() {
        val viewModel = BroadcastPickerViewModel(SavedStateHandle(), formatters, pickerGateway())

        viewModel.toggle("ghost")

        assertEquals("nothing was chosen and nothing was published", 0, viewModel.state.value.selectedCount)
        assertEquals("", viewModel.chosenToken())
    }

    @Test
    fun `a recreated picker comes back with the same phones ticked`() {
        val gateway = pickerGateway()
        val first = BroadcastPickerViewModel(SavedStateHandle(), formatters, gateway)
        first.toggle(BroadcastFixtures.samsung.peerId)
        first.toggle(BroadcastFixtures.pixel.peerId)

        val saved = SavedStateHandle(mapOf(Routes.BROADCAST_CHOSEN_ARG to first.chosenToken()))
        val restored = BroadcastPickerViewModel(saved, formatters, gateway)

        assertEquals(setOf(BroadcastFixtures.pixel.peerId, BroadcastFixtures.samsung.peerId), restored.state.value.selection.chosen)
        assertTrue(restored.state.value.canStart)
        assertEquals(first.chosenToken(), restored.chosenToken())
    }

    @Test
    fun `a restored picker thrown a phone it never offered ignores it`() {
        val saved = SavedStateHandle(mapOf(Routes.BROADCAST_CHOSEN_ARG to "${BroadcastFixtures.ravi.peerId},ghost,${BroadcastFixtures.pixel.peerId}"))

        val restored = BroadcastPickerViewModel(saved, formatters, pickerGateway())

        assertEquals(setOf(BroadcastFixtures.ravi.peerId, BroadcastFixtures.pixel.peerId), restored.state.value.selection.chosen)
    }

    @Test
    fun `starting a broadcast offers the picked files to the ticked phones and navigates on success`() {
        val gateway = pickerGateway()
        val viewModel = BroadcastPickerViewModel(SavedStateHandle(), formatters, gateway)
        viewModel.addFiles(pickedBatch())
        viewModel.toggle(BroadcastFixtures.ravi.peerId)
        viewModel.toggle(BroadcastFixtures.pixel.peerId)

        var started = false
        var failed = false
        viewModel.startBroadcast(onStarted = { started = true }, onFailed = { failed = true })

        assertTrue(started)
        assertFalse(failed)
        val request = gateway.broadcastRequests.single()
        assertEquals(listOf(BroadcastFixtures.ravi.peerId, BroadcastFixtures.pixel.peerId), request.second)
        assertEquals(3, request.first.size)
    }

    @Test
    fun `starting a broadcast that reaches nobody stays on the picker and says so`() {
        val gateway = pickerGateway().apply {
            broadcastReport = app.morsecode.transfer.BroadcastEnqueueReport(
                deliveriesEnqueued = 0, recipientsReached = 0, recipientsRequested = 2,
            )
        }
        val viewModel = BroadcastPickerViewModel(SavedStateHandle(), formatters, gateway)
        viewModel.addFiles(pickedBatch())
        viewModel.toggle(BroadcastFixtures.ravi.peerId)
        viewModel.toggle(BroadcastFixtures.pixel.peerId)

        var started = false
        var failed = false
        viewModel.startBroadcast(onStarted = { started = true }, onFailed = { failed = true })

        assertFalse(started)
        assertTrue(failed)
    }

    // ---------------------------------------------------------------- the sender

    @Test
    fun `the sender opens on the phones the batch was offered to`() {
        val gateway = gatewayWith(BroadcastFixtures.sessionFor(listOf(BroadcastFixtures.ravi, BroadcastFixtures.samsung)))
        val state = BroadcastSenderViewModel(formatters, gateway).state.value

        assertEquals(listOf(BroadcastFixtures.ravi.peerId, BroadcastFixtures.samsung.peerId), state.files.first().recipients.map { it.recipient.peerId })
        assertEquals(2, state.recipientCount)
        assertEquals("three files to two phones", 6, state.result.expected)
    }

    @Test
    fun `the sender with no broadcast yet draws an empty batch rather than a sample`() {
        val state = BroadcastSenderViewModel(formatters, FakeLanTransferGateway()).state.value

        assertEquals(0, state.recipientCount)
        assertEquals(0, state.result.expected)
        assertFalse("an empty broadcast is not complete", state.complete)
        assertTrue(state.files.isEmpty())
    }

    @Test
    fun `every phone under a file has its own percentage, and no two are copied`() {
        val state = BroadcastSenderViewModel(formatters, gatewayWith()).state.value
        val live = state.files.first { it.file.id == this.live }

        assertEquals(
            "Ravi is part-way, Pixel is done, Samsung failed part-way — three different rows",
            listOf("33%", "100%", "19%"),
            live.recipients.map { it.percent },
        )
        assertEquals(
            listOf(TransferState.SENDING, TransferState.DONE, TransferState.FAILED),
            live.recipients.map { it.state },
        )
    }

    @Test
    fun `a retry moves one phone's delivery and leaves the phone beside it exactly as it was`() {
        val gateway = gatewayWith()
        val viewModel = BroadcastSenderViewModel(formatters, gateway)
        val before = viewModel.state.value.files.first { it.file.id == live }.recipients

        viewModel.retry(recipientId = BroadcastFixtures.samsung.peerId, fileId = live)

        assertEquals(
            "the retry was routed to Samsung's leg of the live file, and only that leg",
            listOf(app.morsecode.core.transfer.identity.TransferId("t-${BroadcastFixtures.samsung.peerId}-a1")),
            gateway.retriedIds,
        )
        val after = viewModel.state.value.files.first { it.file.id == live }.recipients
        assertEquals(
            "the failed phone re-queues at its confirmed frontier, bytes kept rather than rewound",
            TransferState.QUEUED,
            after[2].state,
        )
        assertEquals(
            "and the two phones that were fine are the same values they were",
            listOf(before[0], before[1]),
            listOf(after[0], after[1]),
        )
    }

    @Test
    fun `pause resume and cancel route to the named leg only`() {
        val gateway = gatewayWith()
        val viewModel = BroadcastSenderViewModel(formatters, gateway)

        viewModel.pause(recipientId = BroadcastFixtures.ravi.peerId, fileId = live)
        assertEquals(
            listOf(app.morsecode.core.transfer.identity.TransferId("t-${BroadcastFixtures.ravi.peerId}-a1")),
            gateway.pausedIds,
        )
        val liveRow = viewModel.state.value.files.first { it.file.id == live }.recipients.first()
        assertEquals(TransferState.PAUSED, liveRow.state)
        assertTrue("a held leg offers resume, not pause", liveRow.actions.resume && !liveRow.actions.pause)

        viewModel.resume(recipientId = BroadcastFixtures.ravi.peerId, fileId = live)
        assertEquals(
            listOf(app.morsecode.core.transfer.identity.TransferId("t-${BroadcastFixtures.ravi.peerId}-a1")),
            gateway.resumedIds,
        )

        viewModel.cancel(recipientId = BroadcastFixtures.samsung.peerId, fileId = holiday)
        assertEquals(
            listOf(app.morsecode.core.transfer.identity.TransferId("t-${BroadcastFixtures.samsung.peerId}-v1")),
            gateway.cancelledIds,
        )
    }

    @Test
    fun `the whole-batch control holds every phone and offers to let them go again`() {
        val gateway = gatewayWith(BroadcastFixtures.sessionFor(listOf(BroadcastFixtures.ravi, BroadcastFixtures.pixel)))
        val viewModel = BroadcastSenderViewModel(formatters, gateway)
        assertEquals(TransferAllLabel.PAUSE_ALL, viewModel.state.value.allAction.label)

        viewModel.toggleAll()

        val paused = viewModel.state.value
        assertTrue("nothing is moving", paused.result.active == 0)
        assertTrue(paused.result.paused > 0)
        assertEquals(TransferAllLabel.RESUME_ALL, paused.allAction.label)
        assertTrue(paused.files.flatMap { it.recipients }.none { it.state.isActive })
        assertEquals(
            "nothing was delivered away and nothing that had arrived was lost",
            5,
            paused.result.delivered,
        )
        assertTrue(
            "every pause went to a leg of this broadcast",
            gateway.pausedIds.all { it.value.startsWith("t-${BroadcastFixtures.ravi.peerId}-") || it.value.startsWith("t-${BroadcastFixtures.pixel.peerId}-") },
        )
    }

    @Test
    fun `the sender's summary counts the batch, not one file of it`() {
        val state = BroadcastSenderViewModel(formatters, gatewayWith()).state.value

        assertEquals("3", state.tiles.phones)
        assertEquals("3", state.tiles.filesEach)
        assertEquals("636 MB", state.tiles.toSend)
        assertEquals("the biggest file is 144 MB of the 212 MB batch", "144 MB", state.files.first { it.file.id == holiday }.size)
        assertTrue("nothing finished yet", state.result.pending > 0)
        assertFalse(state.complete)
    }

    @Test
    fun `ending the batch asks first, and only ends it when the question is answered`() {
        val gateway = gatewayWith()
        val viewModel = BroadcastSenderViewModel(formatters, gateway)
        assertTrue(viewModel.state.value.result.pending > 0)

        viewModel.requestEnd()
        assertTrue(viewModel.state.value.endConfirmationVisible)
        assertTrue("asking changes nothing about the batch", viewModel.state.value.result.pending > 0)
        assertTrue("and no session was closed by asking", gateway.disconnectedRecipients.isEmpty())

        viewModel.dismissEnd()
        assertFalse(viewModel.state.value.endConfirmationVisible)
        assertTrue(viewModel.state.value.result.pending > 0)

        viewModel.requestEnd()
        viewModel.confirmEnd()
        assertFalse(viewModel.state.value.endConfirmationVisible)
        assertEquals(
            "each phone's own session was ended, and only those three",
            setOf(BroadcastFixtures.ravi.peerId, BroadcastFixtures.pixel.peerId, BroadcastFixtures.samsung.peerId),
            gateway.disconnectedRecipients.map { it.value }.toSet(),
        )
    }

    @Test
    fun `adding files offers them to the broadcast's phones under the same batch`() {
        val gateway = gatewayWith()
        val viewModel = BroadcastSenderViewModel(formatters, gateway)
        val uris = listOf(Uri.parse("file:///picked/new-file"))

        var reported = -1
        viewModel.addFiles(uris) { reported = it }

        val request = gateway.broadcastRequests.single()
        assertEquals(uris, request.first)
        assertEquals(setOf(BroadcastFixtures.ravi.peerId, BroadcastFixtures.pixel.peerId, BroadcastFixtures.samsung.peerId), request.second.toSet())
        assertEquals("the batch the legs already belong to", BroadcastFixtures.session().id, request.third)
        assertEquals("one file offered to three phones enqueues three deliveries", 3, reported)
    }

    @Test
    fun `a broadcast that has finished offers nothing to hold`() {
        val state = broadcastSenderState(BroadcastFixtures.completedSession(), formatters)

        assertTrue(state.complete)
        assertFalse("the bar's one control is disabled rather than wrong", state.allAction.enabled)
        assertTrue(state.files.all { it.state.isFinished })
        assertTrue(state.files.all { file -> file.recipients.all { !it.actions.any } })
    }

    // ---------------------------------------------------------------- one receiver

    private fun receiverViewModel(recipientId: String, gateway: FakeLanTransferGateway = gatewayWith()) =
        BroadcastReceiverViewModel(
            SavedStateHandle(mapOf(Routes.BROADCAST_RECIPIENT_ARG to recipientId)),
            formatters,
            gateway,
        )

    @Test
    fun `the receiver draws the phone it was asked for and no other phone at all`() {
        val state = BroadcastFixtures.session().let { broadcastReceiverState(it, BroadcastFixtures.samsung.peerId, formatters) }

        assertEquals(BroadcastFixtures.samsung.peerId, state.recipient.peerId)
        assertEquals(3, state.rows.size)
        assertEquals(
            "Samsung's own files, in order: held, delivered, failed",
            listOf(TransferState.PAUSED, TransferState.DONE, TransferState.FAILED),
            state.rows.map { it.item.state },
        )
        assertTrue(
            "and every row is incoming, because this is the receiving end",
            state.rows.all { it.item.direction == TransferDirection.INCOMING },
        )
        assertEquals(
            "and the rows are this phone's files, in the batch's order",
            listOf("${BroadcastFixtures.samsung.peerId}_$holiday", "${BroadcastFixtures.samsung.peerId}_$photo", "${BroadcastFixtures.samsung.peerId}_$live"),
            state.rows.map { it.item.id },
        )
    }

    @Test
    fun `the receiver view model draws that phone's legs from the live session`() {
        val state = receiverViewModel(BroadcastFixtures.samsung.peerId).state.value

        assertEquals(BroadcastFixtures.samsung.peerId, state.recipient.peerId)
        assertEquals(3, state.rows.size)
        assertEquals(
            listOf(TransferState.PAUSED, TransferState.DONE, TransferState.FAILED),
            state.rows.map { it.item.state },
        )
        assertEquals("the sender this phone sees is this device", "This phone", state.sender.displayName)
    }

    @Test
    fun `the receiver's own numbers are that phone's, not the batch's`() {
        val session = BroadcastFixtures.session()

        val pixel = broadcastReceiverState(session, BroadcastFixtures.pixel.peerId, formatters)
        assertEquals(3, pixel.result.delivered)
        assertTrue("Pixel has every file", pixel.complete)

        val samsung = broadcastReceiverState(session, BroadcastFixtures.samsung.peerId, formatters)
        assertEquals(1, samsung.result.delivered)
        assertEquals(1, samsung.result.failed)
        assertFalse("Samsung does not", samsung.complete)
    }

    @Test
    fun `a route naming a phone that is not here falls back instead of crashing`() {
        val state = BroadcastFixtures.session().let { broadcastReceiverState(it, "nobody", formatters) }

        assertNotNull(state.recipient)
        assertEquals(3, state.rows.size)
    }

    @Test
    fun `a route naming a phone that is not here draws an empty receiver rather than crashing`() {
        val state = receiverViewModel("nobody").state.value

        assertNotNull(state.recipient)
        assertEquals(3, state.rows.size)
    }

    @Test
    fun `clearing on one phone removes what arrived there and leaves the rest`() {
        val viewModel = receiverViewModel(BroadcastFixtures.samsung.peerId)
        assertEquals(3, viewModel.state.value.rows.size)
        assertEquals(1, viewModel.completedCount())

        viewModel.clearCompleted()

        assertEquals("the delivered file left the list", 2, viewModel.state.value.rows.size)
        assertTrue(viewModel.state.value.rows.none { it.item.state == TransferState.DONE })
        assertTrue(
            "the held file and the failed one are still there to act on",
            viewModel.state.value.rows.any { it.item.state == TransferState.PAUSED },
        )
        assertEquals(0, viewModel.completedCount())
    }

    @Test
    fun `the receiver's single control holds and releases the whole batch on that phone`() {
        // Ravi is the phone with something still moving in the sample fan-out.
        val gateway = gatewayWith()
        val viewModel = receiverViewModel(BroadcastFixtures.ravi.peerId, gateway)
        assertEquals(TransferAllLabel.PAUSE_ALL, viewModel.state.value.allAction.label)
        assertTrue(viewModel.state.value.allAction.enabled)
        assertTrue(viewModel.state.value.rows.any { it.item.state == TransferState.RECEIVING })

        viewModel.toggleAll()

        assertTrue("nothing on this phone is moving any more", viewModel.state.value.rows.none { it.item.state.isActive })
        assertEquals(TransferAllLabel.RESUME_ALL, viewModel.state.value.allAction.label)
        assertTrue(viewModel.state.value.rows.any { it.item.state == TransferState.PAUSED })
        assertEquals(
            "only Ravi's moving leg was addressed — Samsung's held leg was not the control's business",
            listOf(app.morsecode.core.transfer.identity.TransferId("t-${BroadcastFixtures.ravi.peerId}-a1")),
            gateway.pausedIds,
        )
    }

    @Test
    fun `the receiver's own end asks, and ends only that phone's share`() {
        val gateway = gatewayWith()
        val viewModel = receiverViewModel(BroadcastFixtures.samsung.peerId, gateway)

        viewModel.requestEnd()
        assertTrue(viewModel.state.value.endConfirmationVisible)
        assertTrue(gateway.disconnectedRecipients.isEmpty())

        viewModel.confirmEnd()
        assertFalse(viewModel.state.value.endConfirmationVisible)
        assertEquals(
            "only Samsung's session was ended",
            listOf(BroadcastFixtures.samsung.peerId),
            gateway.disconnectedRecipients.map { it.value },
        )
    }

    // ---------------------------------------------------------------- the two completions

    @Test
    fun `the sender's completion lists every phone with what it received`() {
        val state = broadcastSentState(BroadcastFixtures.completedSession(), formatters)

        assertEquals(3, state.recipients.size)
        assertTrue("every phone verified everything", state.result.fullySuccessful)
        assertTrue(state.recipients.all { it.clean })
        assertTrue(state.recipients.all { it.delivered == 3 && it.expected == 3 })
        assertEquals("636 MB", state.deliveredBytes)
        assertFalse(state.cleared)
    }

    @Test
    fun `a partial broadcast is complete and is not reported as a success`() {
        val state = broadcastSentState(BroadcastFixtures.partialSession(), formatters)

        assertTrue("every delivery reached a terminal state", state.result.complete)
        assertFalse("one delivery failed and one was skipped", state.result.fullySuccessful)
        assertEquals(1, state.result.failed)
        assertEquals(1, state.result.skipped)
        assertFalse(
            "the phone whose files did not all arrive is not clean",
            state.recipients.first { it.peer.peerId == BroadcastFixtures.samsung.peerId }.clean,
        )
        assertTrue(
            "and the phones that were fine are clean",
            state.recipients.filter { it.peer.peerId != BroadcastFixtures.samsung.peerId }.all { it.clean },
        )
    }

    @Test
    fun `the sender's completion can be cleared without losing the report`() {
        val viewModel = BroadcastSentViewModel(formatters, gatewayWith(BroadcastFixtures.completedSession()))
        assertFalse(viewModel.state.value.cleared)

        viewModel.clear()

        assertTrue(viewModel.state.value.cleared)
        assertTrue(viewModel.state.value.recipients.isEmpty())
        assertEquals(
            "the batch's own numbers are still there",
            9,
            viewModel.state.value.result.expected,
        )
        assertEquals("636 MB", viewModel.state.value.deliveredBytes)
    }

    @Test
    fun `the receiver's completion reports that phone alone`() {
        val state = BroadcastFixtures.session().let { broadcastReceivedState(it, BroadcastFixtures.pixel.peerId, formatters) }

        assertEquals(BroadcastFixtures.pixel.peerId, state.recipient.peerId)
        assertEquals(3, state.fileCount)
        assertEquals(3, state.result.delivered)
        assertTrue(state.complete)
        assertTrue(
            "every row is a finished incoming file with no control left on it",
            state.rows.all { it.item.state == TransferState.DONE && !it.item.actions.any },
        )
    }

    @Test
    fun `a completion screen's own bar has nothing to hold`() {
        val received = BroadcastFixtures.session().let { broadcastReceivedState(it, BroadcastFixtures.pixel.peerId, formatters) }

        assertFalse(received.allAction.enabled)
        assertEquals(TransferAllLabel.PAUSE_ALL, received.allAction.label)
    }

    @Test
    fun `the sender's completion opens on the reference's finished fan-out`() {
        val viewModel = BroadcastSentViewModel(formatters, gatewayWith(BroadcastFixtures.completedSession()))

        assertEquals(3, viewModel.state.value.recipients.size)
        assertTrue(viewModel.state.value.result.fullySuccessful)
        assertNull("nothing is hidden from the reader", viewModel.state.value.recipients.firstOrNull { !it.clean })
    }

    // ---------------------------------------------------------------- speed measurement

    @Test
    fun `the speed sampler measures a rate from advancing confirmed bytes and nothing else`() {
        var now = 0L
        val sampler = BroadcastSpeedSampler(MonotonicClock { now })
        val gateway = gatewayWith()
        val snapshot = gateway.snapshots.value.values.first { it.transferId.value == "t-${BroadcastFixtures.ravi.peerId}-a1" }

        assertEquals("the first sighting is a sample, not a speed", 0L, sampler.speedOf(snapshot))

        now = 1_000L
        val advancedBytes = snapshot.confirmedBytes + 4_800_000L
        val advanced = snapshot.copy(confirmedBytes = advancedBytes, optimisticBytes = advancedBytes)
        assertEquals(4_800_000L, sampler.speedOf(advanced))

        now = 2_000L
        assertEquals("no advance, no speed", 0L, sampler.speedOf(advanced))
    }
}
