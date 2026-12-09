package com.sealctl.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import androidx.work.WorkManager
import com.sealctl.core.app.DelayPhase
import com.sealctl.core.app.DelayReason
import com.sealctl.core.app.TrustedPlace
import com.sealctl.core.app.delayReason
import com.sealctl.core.app.delayReasonCode
import com.sealctl.core.app.placeSettlesAt
import com.sealctl.core.app.delayPhase
import com.sealctl.core.app.runningPhoneAction
import com.sealctl.core.Decision
import com.sealctl.core.MachineMessage
import com.sealctl.core.MessageKind
import com.sealctl.core.Notice
import com.sealctl.core.PairingOffer
import com.sealctl.core.PhoneKeys
import com.sealctl.core.Place as PlaceKind
import com.sealctl.core.PlanApproval
import com.sealctl.core.PlanAssembler
import com.sealctl.core.RefuseReason
import com.sealctl.core.Request
import com.sealctl.core.RequestKind
import com.sealctl.core.Root
import com.sealctl.core.app.Asking
import com.sealctl.core.app.DecideContext
import com.sealctl.core.app.DelayedAction
import com.sealctl.core.app.DeviceInfo
import com.sealctl.core.app.Event
import com.sealctl.core.app.GrantRecord
import com.sealctl.core.app.Hold
import com.sealctl.core.app.HandbackReport
import com.sealctl.core.app.KeyRefRecord
import com.sealctl.core.app.LocalEvent
import com.sealctl.core.app.LocalState
import com.sealctl.core.app.LocationAccess
import com.sealctl.core.app.LocationSample
import com.sealctl.core.app.Machine
import com.sealctl.core.app.MachineSeen
import com.sealctl.core.app.PlaceCandidate
import com.sealctl.core.app.PlanApprovalRecord
import com.sealctl.core.app.PlanItemRecord
import com.sealctl.core.app.ReplyOption
import com.sealctl.core.app.State
import com.sealctl.core.app.Store
import com.sealctl.core.app.Verdict
import com.sealctl.core.app.decide
import com.sealctl.core.app.decodeState
import com.sealctl.core.app.machineDisplayName
import com.sealctl.core.app.randomId
import com.sealctl.core.openMachineStatus
import com.sealctl.core.openRequest
import com.sealctl.core.pairingProof
import com.sealctl.core.sealMachineMessage
import com.sealctl.core.sealPlanKeysReply
import com.sealctl.core.sealPlanPartReply
import com.sealctl.core.sealReply
import com.sealctl.core.sealReportReply
import com.sealctl.core.stateOpen
import com.sealctl.core.stateSeal
import com.sealctl.notify.NoteAction
import com.sealctl.notify.Notify
import com.sealctl.notify.RequestNote
import com.sealctl.places.Fence
import com.sealctl.places.Fix
import com.sealctl.places.LocationPermissions
import com.sealctl.places.PlaceMemory
import com.sealctl.places.Places
import com.sealctl.relay.ClockSkewException
import com.sealctl.relay.ConflictException
import com.sealctl.relay.PhoneSocket
import com.sealctl.relay.RateLimitedException
import com.sealctl.relay.RelayClient
import com.sealctl.relay.RelayException
import com.sealctl.relay.RelayRequest
import com.sealctl.relay.UnavailableException
import com.sealctl.relay.str
import com.sealctl.relay.strOrNull
import com.sealctl.relay.long
import com.sealctl.vault.Biometric
import com.sealctl.vault.KeysInvalidatedException
import com.sealctl.vault.Vault
import java.io.File
import java.io.IOException
import java.util.TimeZone
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** A request on this phone waiting for an answer from the person. */
data class Waiting(
    val relay: RelayRequest,
    val request: Request,
    val verdict: Verdict,
    val machine: Machine,
    val seenAt: Long,
    val expired: Boolean = false,
    val plan: com.sealctl.core.RequestPlan? = null,
) {
    /** When this phone stops offering the request, on its own clock (SPEC.md 8.5). */
    val deadline: Long get() = Answers.deadline(seenAt, relay.created, relay.expires)
}

/** Banners on the Machines tab (SPEC.md 11.20). */
data class Banners(
    val offline: Boolean = false,
    val relayDown: Boolean = false,
    val rateLimitedUntil: Long = 0,
    val clockSkew: Boolean = false,
    val signatureRefused: Boolean = false,
)

/** The app's phases (SPEC.md 6.1). */
sealed class Phase {
    data object Loading : Phase()
    data object NeedsScreenLock : Phase()
    data object NoWords : Phase()
    data class BackupFound(val fingerprint: String, val created: Long) : Phase()
    data object CardUnchecked : Phase()
    data class Onboarding(val step: Int) : Phase()
    data object Ready : Phase()
    data class WordsLost(val invalidated: Boolean) : Phase()
}

/** A short confirmation after an answer (SPEC.md 11.7 "After an answer"). */
data class Toast(val text: String)

/**
 * The approval path, sync and everything that talks to the relay. One per process (SPEC.md
 * 6.3): Rust calls on Dispatchers.Default, network on Dispatchers.IO.
 */
class Engine(
    private val context: Context,
    val vault: Vault,
    val store: Store,
    relayUrl: String,
    val places: Places,
) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile private var phoneKeysCache: PhoneKeys? = null
    /** The rate-limit window, kept for a process started later (a push, a notification action). */
    private val relayPrefs = context.getSharedPreferences("relay", Context.MODE_PRIVATE)
    val relay = RelayClient(
        relayUrl, { phoneKeys() },
        onRelayTime = { t -> safe { store.relayTime(t.toULong()) } },
        onAccepted = { t -> safe { store.relayAccepted(t.toULong()) } },
        rateLimitedUntil = Polling.keptWindow(relayPrefs.getLong(RATE_LIMITED_UNTIL, 0), System.currentTimeMillis()),
        onRateLimited = { until -> relayPrefs.edit().putLong(RATE_LIMITED_UNTIL, until).apply() },
        // the staging build's developer key for the staging relay; empty in debug and release
        stagingKey = BuildConfig.STAGING_RELAY_KEY,
    )

    /** An erase cut short by a stop is finished before anything reads the database (SPEC.md 11.19). */
    private val eraseMarker = EraseMarker(File(context.noBackupFilesDir, "erasing"))

    init {
        if (eraseMarker.resume(::eraseKeysAndData)) dlog("finished an erase that did not end")
    }

    val phase = MutableStateFlow<Phase>(Phase.Loading)
    val state = MutableStateFlow(safe { store.snapshot() } ?: emptyState())
    val local = MutableStateFlow(safe { store.local() } ?: emptyLocal())
    val waiting = MutableStateFlow<List<Waiting>>(emptyList())
    val banners = MutableStateFlow(Banners())
    /** Locks sent that no status has answered yet, by machine: the card shows "Locking…" (SPEC.md 11.8). */
    val lockMarks = MutableStateFlow(LockMarks.decode(relayPrefs.getString(LOCK_MARKS, null)))
    private val _toasts = MutableSharedFlow<Toast>(extraBufferCapacity = 8)
    val toasts: SharedFlow<Toast> = _toasts

    fun toast(text: String) { _toasts.tryEmit(Toast(text)) }
    val foreground = MutableStateFlow(false)
    /**
     * The trusted place the phone is inside, from geofence transitions, kept across a restart
     * of the process ([PlaceMemory]). It counts for decisions only through [here].
     */
    val currentPlace = MutableStateFlow<String?>(null)
    /** A place candidate to offer ("Trust this place?"). */
    val placeOffer = MutableStateFlow<PlaceCandidate?>(null)
    /** The relay answered or failed for a level 3 delayed record: refresh the screens. */
    val delayedTick = MutableStateFlow(0L)

    private val assemblers = HashMap<String, PlanAssembler>()
    private val approvalLock = Mutex()
    private val sockets = ForegroundSocket(
        create = {
            PhoneSocket(relay, scope, onMessage = ::onSocketMessage, onConnected = {
                scope.launch { catchUp() }
            }, onState = { ok -> banners.value = banners.value.copy(relayDown = !ok && !banners.value.offline) })
        },
        start = { it.start() },
        stop = { it.stop() },
    )
    /** Requests whose answer is on its way (SPEC.md 8.5). */
    private val inFlight = InFlight()
    /** Cancels sent again from the relay's list, and what the relay answered (SPEC.md 11.23). */
    private val cancelResends = CancelResends()
    /** Delayed ids this install is registering with the relay (SPEC.md 11.23). */
    private val startingDelayed = StartingDelayed()
    /** One start of each kind of action on the phone at a time: a second tap finds the first's record. */
    private val phoneStarts = PhoneActionStarts()
    /** Places this install announced whose `finish` is on its way: each is confirmed once. */
    private val placeConfirms = PlaceConfirms()
    /** Leaving trusted places: exits by place, and the machines allowed there (SPEC.md 11.9). */
    private val placeExits = PlaceExits(
        grantsLeft = { ids -> safe { store.grantsLeft(ids, offset()) }.orEmpty() },
        places = { state.value.places },
        machine = ::machine,
        lock = { m, g -> lockOutcome(m, "place", userTapped = false, grant = g) == Outbox.Result.SENT },
        onLocked = { applyLocal(LocalEvent.GrantLocked(it)) },
    )
    /**
     * Locks and notices the relay did not take (no answer, a `5xx`, `503 maintenance` with
     * `Retry-After`, the rate-limit window), kept across a restart and sent again (SPEC.md 9.6).
     */
    private val outbox = Outbox(
        file = File(context.noBackupFilesDir, "outbox.json"),
        now = ::clockNow,
        post = { o, tapped ->
            try {
                relay.postMessage(o.machine, o.sealed, tapped)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                relayFailed(e); throw e
            }
        },
        live = { key -> machine(key) != null },
        // A place's lock that went after it was queued: its allowance is locked now.
        delivered = { o ->
            o.grant?.let { applyLocal(LocalEvent.GrantLocked(it)) }
            if (o.lock) updateMarks { LockMarks.accepted(it, o.machine, System.currentTimeMillis()) }
        },
        wake = ::wakeOutbox,
    )
    private var outboxTimer: Job? = null
    /** The outbox's job that outlives the process; JVM tests give their own. */
    @androidx.annotation.VisibleForTesting
    var scheduleOutboxWork: (Long) -> Unit = { ms -> runCatching { OutboxWorker.schedule(context, ms) } }
    private var uploadJob: Job? = null
    private var onWifi = false
    /** Location permission, read at every decision; instrumented tests give their own. */
    @androidx.annotation.VisibleForTesting
    var permissions: LocationPermissions = places
    /** One location fix, for a missed exit; instrumented tests give their own. */
    @androidx.annotation.VisibleForTesting
    var locate: suspend () -> Fix? = { places.sample() }
    /** Instrumented tests only: takes the lock messages instead of the relay. */
    @androidx.annotation.VisibleForTesting
    var lockSender: (suspend (Machine, String) -> Boolean)? = null
    private val placeMemory = PlaceMemory(context)
    /** The geofences are registered (SPEC.md 11.9); false sends the next foreground to register them. */
    @Volatile private var fencesOn = false

    init {
        watchNetwork()
        restorePlace()
        // Locks and notices an earlier process could not send.
        if (outbox.pending().isNotEmpty()) wakeOutbox(0)
    }

    // ---------- keys ----------

    fun phoneKeys(): PhoneKeys? {
        phoneKeysCache?.let { return it }
        return try {
            vault.readPhoneKeys()?.also { phoneKeysCache = it }
        } catch (e: KeysInvalidatedException) {
            phase.value = Phase.WordsLost(invalidated = true)
            null
        } catch (e: Exception) {
            null
        }
    }

    fun forgetPhoneKeys() {
        phoneKeysCache?.destroy()
        phoneKeysCache = null
    }

    /** Runs [block] with the root, then destroys it. Null when the phone is locked. */
    fun <T> withRoot(block: (Root) -> T): T? {
        val root = try {
            vault.readRoot()
        } catch (e: KeysInvalidatedException) {
            phase.value = Phase.WordsLost(invalidated = true)
            return null
        } catch (e: Exception) {
            return null
        }
        return try { block(root) } finally { root.destroy() }
    }

    // ---------- state ----------

    fun refreshState() {
        safe { store.snapshot() }?.let { state.value = it }
        safe { store.local() }?.let { local.value = it }
    }

    fun apply(event: Event, upload: Boolean = false) {
        safe { store.apply(event) }?.let { state.value = it }
        safe { store.local() }?.let { local.value = it }
        scheduleUpload(if (upload) 0 else 10_000)
    }

    fun applyLocal(event: LocalEvent) {
        safe { store.applyLocal(event) }?.let { local.value = it }
    }

    fun liveMachines(): List<Machine> = state.value.machines.filter { !it.deleted }

    fun machine(key: String): Machine? = liveMachines().firstOrNull { it.key == key }

    fun displayName(m: Machine): String = machineDisplayName(m)

    fun offset(): Int = TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 1000

    // ---------- the corrected clock (SPEC.md 8.1) ----------

    /**
     * The clock every security window is counted on: holds, plans, the level 3 delay and
     * places. The system clock only when the store can't be read.
     */
    fun clockNow(): Long = safe { store.clockNow().now.toLong() } ?: System.currentTimeMillis()

    /** Learns the relay's time from `/v1/health`. False when the relay can't be reached. */
    suspend fun refreshClock(): Boolean = relay.relayTime() != null

    /**
     * Before a level 3 decision at a place added by hand: a stale clock would not let the place
     * lift the delay, so the relay's time is asked first.
     */
    private suspend fun freshClockAtHandAddedPlace() {
        val place = currentPlace.value?.let { id -> state.value.places.firstOrNull { it.id == id && !it.deleted } } ?: return
        if (place.manual && safe { store.clockNow().fresh } != true) refreshClock()
    }

    // ---------- phase ----------

    suspend fun computePhase() {
        refreshState()
        phase.value = when {
            !vault.isDeviceSecure() -> Phase.NeedsScreenLock
            vault.hasRoot() && vault.hasPhoneKeys() -> {
                if (phoneKeys() == null && phase.value is Phase.WordsLost) return
                val words = state.value.words
                val step = local.value.onboardingStep.toInt()
                when {
                    words == null || words.writtenOn.isEmpty() -> Phase.CardUnchecked
                    step in 7..10 -> Phase.Onboarding(step)
                    else -> Phase.Ready
                }
            }
            else -> {
                val item = withContext(Dispatchers.IO) { Graph.blockStore.read() }
                val decoded = item?.let { runCatching { com.sealctl.core.backupItemDecode(it) }.getOrNull() }
                if (decoded != null) {
                    decoded.words.destroy()
                    Phase.BackupFound(decoded.fingerprint, decoded.created.toLong())
                } else Phase.NoWords
            }
        }
    }

    // ---------- foreground: socket and catch-up ----------

    /** The app came to the foreground: the number to hand to [onForeground] (SPEC.md 8.3). */
    fun started(): Long {
        val t = sockets.started()
        foreground.value = true
        return t
    }

    /**
     * Opens the socket and catches up, unless the app left the foreground since [turn] began:
     * a stop that came first leaves no socket open in the background.
     */
    fun onForeground(turn: Long = sockets.now()) {
        if (phase.value != Phase.Ready || relayDataDeleted || phoneKeys() == null) return
        if (!sockets.open(turn) { foreground.value = true }) return
        scope.launch {
            // The relay's time, for every security window (SPEC.md 8.1).
            refreshClock()
            // Locks and notices that waited for the relay.
            flushOutbox()
            // Cancels first: a plan whose delay was cancelled while away hands out no keys.
            refreshDelayed()
            catchUp()
            refreshStatus()
            refreshMachines()
            if (System.currentTimeMillis() - local.value.lastDownload.toLong() > 3_600_000) download()
            if (local.value.dirty) scheduleUpload(0)
            registerPush()
            // Location "Allow all the time" given in the system settings: places count from now.
            if (!fencesOn && location() == LocationAccess.ALWAYS && state.value.places.any { !it.deleted }) monitorPlaces()
            // Taken away: leaving a place would go unnoticed (SPEC.md 11.9).
            if (location() != LocationAccess.ALWAYS) lockUnwatched()
            // An exit the geofences missed while the app was away.
            checkPlaceByFix(FOREGROUND_FIX_GAP_MS)
        }
    }

    fun onBackground() {
        // Under the socket's lock: an onForeground already past its check sets it back otherwise.
        sockets.stopped { foreground.value = false }
    }

    /** Erase: the socket closes, and the app, still on screen, keeps its turn (onboarding again opens it). */
    fun closeSocket() = sockets.close()

    /**
     * Erase on this phone (SPEC.md 11.19): the keys, then the database, under [eraseMarker], so
     * that a stop between the two is finished at the next start. False when the database could
     * not be erased (the next start tries again).
     */
    suspend fun eraseLocal(): Boolean = withContext(Dispatchers.Default) {
        closeSocket()
        val done = eraseMarker.erasing(::eraseKeysAndData)
        refreshState()
        waiting.value = emptyList()
        done
    }

    private fun eraseKeysAndData(): Boolean {
        outbox.clear()
        updateMarks { emptyMap() }
        vault.erase()
        forgetPhoneKeys()
        return safe { store.erase() } != null
    }

    /**
     * Leave sealctl from step 5 on: the relay data is being deleted or is gone, so foreground
     * work does not call the relay, which would only be refused or bring the phone back (SPEC.md 11.22).
     */
    private val relayDataDeleted: Boolean get() = local.value.leaveStep >= 5u

    private fun onSocketMessage(o: JsonObject) {
        when (o.str("type")) {
            "request" -> scope.launch { handle(RelayClient.parseRequest(o), fromPush = false) }
            "status" -> scope.launch { refreshStatus() }
            "delayed" -> scope.launch { refreshDelayed() }
            "cancelled" -> scope.launch {
                delayedCancelled(o.str("id"), o.strOrNull("by"))
                refreshDelayed()
            }
        }
    }

    /**
     * Lists pending requests and handles each (after a push, on foreground, on reconnect).
     * False when the relay could not be asked.
     */
    suspend fun catchUp(fromPush: Boolean = false): Boolean {
        if (relayDataDeleted || phoneKeys() == null) return false
        // A request seen after this was asked for may be newer than the list.
        val asked = System.currentTimeMillis()
        val list = try {
            relay.requests().also { relayOk() }
        } catch (e: Exception) {
            relayFailed(e); return false
        }
        for (r in list) handle(r, fromPush)
        // Requests that left the relay list expired or were answered elsewhere.
        val ids = list.map { it.id }.toSet()
        val now = System.currentTimeMillis()
        val gone = mutableSetOf<String>()
        // No answer claims a card meanwhile: one on its way decides itself.
        inFlight.withAnswering { answering ->
            waiting.update { current ->
                gone.clear()
                current.map {
                    if (it.relay.id !in ids && !it.expired && it.relay.id !in answering && (it.deadline < now || it.seenAt < asked)) {
                        gone += it.relay.id
                        it.copy(expired = true)
                    } else it
                }
            }
        }
        for (id in gone) Notify.cancel(context, id)
        return true
    }

    private fun relayOk() {
        banners.value = banners.value.copy(relayDown = false, offline = false, clockSkew = false)
    }

    private fun relayFailed(e: Exception) {
        banners.value = when (e) {
            is ClockSkewException -> banners.value.copy(clockSkew = true)
            is RateLimitedException -> banners.value.copy(rateLimitedUntil = e.until)
            is RelayException -> if (e.status == 401) banners.value.copy(signatureRefused = true)
                else if (e.status >= 500 || e.status == 0) banners.value.copy(relayDown = true) else banners.value
            is IOException -> banners.value.copy(relayDown = !banners.value.offline)
            else -> banners.value
        }
        dlog("relay call failed: ${e.javaClass.simpleName}")
    }

    // ---------- the approval path (SPEC.md 9.1) ----------

    suspend fun handle(r: RelayRequest, fromPush: Boolean) = approvalLock.withLock {
        if (waiting.value.any { it.relay.id == r.id && !it.expired }) return@withLock
        if (!safeBool { store.seeRequest(r.id, r.machine, r.expires.toULong()) }) return@withLock
        val machine = machine(r.machine)
        if (machine == null) {
            safe { store.closeRequest(r.id, "ignored") }
            return@withLock
        }
        val keys = phoneKeys() ?: return@withLock
        val req = try {
            openRequest(keys, r.machine, r.id, r.sealed)
        } catch (e: Exception) {
            dlog("request refused by the core: ${e.javaClass.simpleName}")
            safe { store.closeRequest(r.id, "ignored") }
            return@withLock
        }
        var plan: com.sealctl.core.RequestPlan? = null
        if (req.kind() == RequestKind.UNSEAL) {
            plan = try {
                assemblers.getOrPut(r.machine) { PlanAssembler() }.add(req)
            } catch (e: Exception) {
                reply(req, r, Decision.Refuse(RefuseReason.BAD_LABEL), "ignored", allowed = false, userTapped = false)
                return@withLock
            }
        }
        if (req.level() >= 3u) freshClockAtHandAddedPlace()
        val mark = placeMark()
        val hash = req.plan()?.hash
        val found = Plans.forRequest(local.value.plans, local.value.delayed, r.machine, hash)
        var verdict = decide(req, context(r, machine, found))
        if (verdict.asking == Asking.PLAN_KEYS && Plans.needsRelayCheck(found)) {
            // A cancel made on a computer reaches this phone only by the socket, a push or a refresh:
            // ask the relay before a delayed plan hands out keys. Without an answer, ask the person.
            val fetched = refreshDelayed()
            verdict = decide(req, context(r, machine, Plans.afterRelayCheck(fetched, local.value.plans, local.value.delayed, r.machine, hash)))
        }
        when (verdict.asking) {
            Asking.SILENT -> silent(req, r)
            Asking.AUTOMATIC -> {
                val d = verdict.automatic ?: return@withLock
                when (send(req, r, d, "automatic", allowed = true, remember = false, decidedAt = mark, userTapped = false)) {
                    Sent.POSTED -> Notify.show(
                        context, Notify.ANSWERED, "auto-${r.id}",
                        Texts.answeredByItself(displayName(machine), placeName()), null, timeoutMs = 60_000,
                    )
                    Sent.FAILED, Sent.LOCKED -> {
                        // Fail closed: the person answers instead of the request waiting unseen (SPEC.md 9.1).
                        val again = runCatching { openRequest(keys, r.machine, r.id, r.sealed) }.getOrNull() ?: return@withLock
                        ask(again, r, verdict.copy(asking = Asking.ONE_TAP, automatic = null), machine, plan, fromPush)
                    }
                    Sent.GONE -> {}
                }
            }
            Asking.PLAN_KEYS -> planKeys(req, r)
            Asking.REFUSED -> {
                val err = verdict.refuse ?: RefuseReason.UNSUPPORTED
                reply(req, r, Decision.Refuse(err), "denied", allowed = false, userTapped = false)
                if (err == RefuseReason.NOT_NEAR || err == RefuseReason.NO_BIOMETRICS) {
                    val text = if (err == RefuseReason.NOT_NEAR) Texts.notNear(displayName(machine)) else Texts.NO_BIOMETRICS
                    Notify.show(context, Notify.SENSITIVE, "refused-${r.id}", text, null)
                }
            }
            Asking.ONE_TAP, Asking.IN_APP -> ask(req, r, verdict, machine, plan, fromPush)
        }
    }

    /** Puts a request on the card, with a notification when the app is not on screen. */
    private fun ask(req: Request, r: RelayRequest, verdict: Verdict, machine: Machine, plan: com.sealctl.core.RequestPlan?, fromPush: Boolean) {
        val w = Waiting(r, req, verdict, machine, System.currentTimeMillis(), plan = plan ?: req.plan())
        waiting.update { list -> list.filter { it.relay.id != r.id } + w }
        // The agent's one-time note shows on the card (SPEC.md 11.11).
        if (!foreground.value || fromPush) showNotification(w)
        scheduleExpiry(w)
    }

    private fun context(r: RelayRequest, machine: Machine, plan: PlanApprovalRecord?): DecideContext {
        val l = local.value
        val s = state.value
        val unlocked = !vault.isDeviceLocked() && vault.canReadRoot()
        val status = machine.lastStatus
        val open = status?.session == "open" && status.left?.let { left ->
            // `reportedAt` is stamped by the store on the corrected clock.
            (clockNow() - status.reportedAt.toLong()) / 1000 < left.toLong()
        } ?: false
        return DecideContext(
            now = clockNow().toULong(),
            utcOffsetSecs = offset(),
            phoneUnlocked = unlocked,
            near = r.near,
            onWifi = onWifi,
            location = location(),
            currentPlace = here(),
            currentPlaceSettled = placeSettled(),
            day = l.days.firstOrNull { it.machine == r.machine },
            answers = s.answers.filter { !it.deleted },
            sessionOpen = open,
            hold = l.holds.firstOrNull { it.machine == r.machine },
            biometrics = Biometric.availability(context),
            plan = plan,
        )
    }

    private fun placeName(): String? =
        currentPlace.value?.let { id -> state.value.places.firstOrNull { it.id == id && !it.deleted }?.name }

    /** The location access the shared core decides with (SPEC.md 9.4). */
    fun location(): LocationAccess = PlaceRules.access(permissions.hasForeground(), permissions.hasBackground())

    /**
     * The trusted place that counts now: the one the phone is inside, only while location is
     * allowed all the time. Without it, leaving would go unnoticed and nothing would lock.
     */
    fun here(): String? = PlaceRules.here(currentPlace.value, location(), state.value.places)

    fun placeKind(): PlaceKind = com.sealctl.core.app.placeKind(location(), here())

    /**
     * The place the phone is inside also lifts the level 3 delay: one whose trusting the relay
     * confirmed after its two hours; an older one added by hand two hours after it was added on
     * the corrected clock, and never while that clock is stale (SPEC.md 8.1, 9.6, 11.9).
     */
    fun placeSettled(): Boolean = here()
        ?.let { id -> state.value.places.firstOrNull { it.id == id && !it.deleted } }
        ?.let { safe { store.placeSettledNow(it) } } ?: false

    /** A level 3 action happens at once here (SPEC.md 9.6). */
    fun delayLifted(): Boolean = placeKind() == PlaceKind.TRUSTED && placeSettled()

    /** The trusted place the phone is inside, while it counts ([here]). */
    fun herePlace(): TrustedPlace? = here()?.let { id -> state.value.places.firstOrNull { it.id == id && !it.deleted } }

    /** Why a level 3 action would wait two hours if it started now (SPEC.md 11.23). */
    fun delayReasonNow(): DelayReason =
        delayReason(location(), herePlace(), placeSettled(), state.value.places.any { !it.deleted })

    private suspend fun silent(req: Request, r: RelayRequest) {
        val keys = phoneKeys() ?: return
        if (req.kind() == RequestKind.UNSEAL) {
            val sealed = runCatching { sealPlanPartReply(keys, req) }.getOrNull() ?: return
            post(r, sealed, null, userTapped = false)
            safe { store.closeRequest(r.id, "answered") }
            return
        }
        val result = safe { store.applyReport(req, offset()) }
        req.status()?.let { statusSeen(r.machine, it) }
        refreshState()
        val sealed = runCatching { sealReportReply(keys, req, result?.ack, emptyList()) }.getOrNull() ?: return
        post(r, sealed, null, userTapped = false)
        safe { store.closeRequest(r.id, "answered") }
        result?.handback?.let { reportArrived(it) }
        // An Open machine reports while it stays Open: a moment to notice an exit the geofences missed.
        scope.launch { checkPlaceByFix(BACKGROUND_FIX_GAP_MS) }
    }

    private fun reportArrived(report: HandbackReport) {
        val failed = report.items.count { it.state == "failed" }
        val done = report.items.count { it.state == "done" }
        Notify.show(
            context, Notify.SENSITIVE, "report-${report.id}",
            Texts.handedBack(report.machineName, done, failed), null, screen = "report:${report.id}",
        )
        // Tell every other machine (SPEC.md 9.6 Report).
        scope.launch {
            sendNotice("unseal_all", "done", report.machine, null, null, done, failed, report.items.count { it.state == "skipped" })
        }
    }

    private suspend fun planKeys(req: Request, r: RelayRequest) {
        val keys = phoneKeys() ?: return
        // The same plan decide() matched: live, with this request's hash.
        val hash = req.plan()?.hash ?: return
        val plan = Plans.forRequest(local.value.plans, local.value.delayed, r.machine, hash)?.takeIf { it.planHash == hash } ?: return
        val approval = PlanApproval(plan.machine, plan.planHash, plan.notBefore, plan.keys.map { com.sealctl.core.KeyRef(it.purpose, it.id) })
        val sealed = withRoot { root -> runCatching { sealPlanKeysReply(root, keys, req, approval) }.getOrNull() } ?: return
        if (post(r, sealed, null, userTapped = false).first == Sent.POSTED) {
            safe { store.answered(req, "in_session", true, false, here(), false, offset()) }
            refreshState()
        }
    }

    private fun scheduleExpiry(w: Waiting) {
        scope.launch {
            val left = w.deadline - System.currentTimeMillis()
            if (left > 0) delay(left)
            expire(w.relay.id)
        }
    }

    /**
     * The card's time is up. While an answer is on its way the answer decides: the relay takes
     * it, or the answer closes the card when it fails after the deadline.
     */
    private fun expire(id: String) {
        // One step with an answer's claim: of the two, only one gets the card.
        val w = inFlight.unlessAnswering(id) {
            val w = waiting.value.firstOrNull { it.relay.id == id && !it.expired } ?: return@unlessAnswering null
            waiting.update { list -> list.map { if (it.relay.id == id) it.copy(expired = true) else it } }
            w
        } ?: return
        Notify.cancel(context, id)
        safe { store.closeRequest(id, "expired") }
        safe { store.answered(w.request, "expired", false, false, null, false, offset()) }
        refreshState()
    }

    /** Removes an expired card from the list ("Close"). */
    fun dismiss(id: String) {
        waiting.update { list -> list.filter { it.relay.id != id } }
    }

    /** [body] replaces the request's text, for "Couldn't send your answer — try again." */
    private fun showNotification(w: Waiting, body: String? = null) {
        val name = displayName(w.machine)
        val t = Texts.notification(w, name).let { if (body != null) it.first to body else it }
        val actions = if (w.verdict.asking == Asking.ONE_TAP) w.verdict.options.map {
            NoteAction(it.name, Texts.button(it, w.verdict.kind), authRequired = it != ReplyOption.DENY)
        } else emptyList()
        Notify.showRequest(
            context,
            RequestNote(w.relay.id, w.machine.key, t.first, t.second, w.deadline, actions, sensitive = w.verdict.asking != Asking.ONE_TAP),
        )
    }

    /** The decision a button stands for. */
    fun decisionFor(w: Waiting, option: ReplyOption): Pair<Decision, String> {
        val place = placeKind()
        return when (option) {
            ReplyOption.ALLOW_SESSION ->
                (if (w.verdict.agentFirstUse) Decision.Remember(place) else Decision.Session(place)) to "one_tap"
            ReplyOption.ALLOW -> (if (w.verdict.kind == RequestKind.AGENT) Decision.Remember(place) else Decision.Session(place)) to "one_tap"
            ReplyOption.ALLOW_ONCE -> Decision.Once(place) to "once"
            ReplyOption.DENY -> Decision.Deny to "denied"
            ReplyOption.CONFIRM -> Decision.Once(place) to "confirmed"
        }
    }

    /**
     * Answers a waiting one-tap request (card button or notification action). A tap after the
     * card's time, or an answer already on its way (a notification action and the card at
     * once), sends nothing. A reply the relay did not take keeps the card and says so (SPEC.md
     * 8.5, 11.7).
     */
    suspend fun answer(id: String, option: ReplyOption): Boolean = answerOutcome(id, option) == Sent.POSTED

    private suspend fun answerOutcome(id: String, option: ReplyOption): Sent? {
        var late = false
        // The card and its time are checked in the same step as the claim, against the timer.
        val w = inFlight.claim(id) {
            val w = waiting.value.firstOrNull { it.relay.id == id && !it.expired }
            when {
                w == null || w.verdict.asking != Asking.ONE_TAP || option !in w.verdict.options -> null
                System.currentTimeMillis() >= w.deadline -> { late = true; null }
                else -> w
            }
        }
        if (w == null) {
            // The timer ran late (it stops while the phone sleeps): the card stops waiting.
            if (late) { expire(id); return Sent.GONE }
            return null
        }
        // In the engine's scope: a screen that goes away does not stop the answer halfway.
        return scope.async {
            val mark = placeMark()
            val (decision, outcome) = decisionFor(w, option)
            val sent = answerClaimed(w) {
                send(w.request, w.relay, decision, outcome, allowed = option != ReplyOption.DENY,
                    remember = decision is Decision.Remember, decidedAt = mark)
            }
            when (sent) {
                Sent.POSTED -> {
                    waiting.update { list -> list.filter { it.relay.id != id } }
                    Notify.cancel(context, id)
                    if (w.verdict.agentFirstUse) applyLocal(LocalEvent.AgentNoteShown)
                    _toasts.tryEmit(Toast(Texts.afterAnswer(option, w)))
                }
                Sent.FAILED -> if (waiting.value.any { it.relay.id == id && !it.expired }) {
                    _toasts.tryEmit(Toast(Texts.ANSWER_NOT_SENT))
                }
                // `404 gone` says "stopped waiting"; send() said "Unlock your phone to answer."
                Sent.GONE, Sent.LOCKED -> {}
            }
            sent
        }.await()
    }

    /**
     * Answers card [w], already claimed, with [body]. A reply that did not go closes the card
     * when its time is up, or sets its timer again (it may have fired meanwhile) (SPEC.md 8.5).
     */
    private suspend fun answerClaimed(w: Waiting, body: suspend () -> Sent): Sent {
        val id = w.relay.id
        val sent = try { body() } finally { inFlight.done(id) }
        if (sent != Sent.POSTED && waiting.value.any { it.relay.id == id && !it.expired }) {
            if (sent == Sent.GONE || System.currentTimeMillis() >= w.deadline) expire(id) else scheduleExpiry(w)
        }
        return sent
    }

    /**
     * Answers the card of [w] with [body], given the card as it is now (a reply that did not go
     * opened its request again): one answer per request at a time. Null when the card is gone
     * or an answer to it is on its way.
     */
    private suspend fun answerCard(w: Waiting, body: suspend (Waiting) -> Sent): Sent? {
        val card = inFlight.claim(w.relay.id) { waiting.value.firstOrNull { it.relay.id == w.relay.id && !it.expired } }
            ?: return null
        return answerClaimed(card) { body(card) }
    }

    /**
     * A notification action: fetch the request again if this process did not see it. When the
     * answer can't be sent, the request's notification comes back saying so (SPEC.md 10.2).
     */
    suspend fun answerFromNotification(id: String, action: String) {
        val option = runCatching { ReplyOption.valueOf(action) }.getOrNull() ?: return
        if (waiting.value.none { it.relay.id == id } && !catchUp(fromPush = false)) {
            Notify.show(context, Notify.REQUESTS, id, Texts.REQUEST_TITLE, Texts.ANSWER_NOT_SENT)
            return
        }
        if (option != ReplyOption.DENY && !vault.canReadRoot()) {
            val w = waiting.value.firstOrNull { it.relay.id == id }
            Notify.show(context, Notify.REQUESTS, "unlock-$id", Texts.unlockToAnswer(w?.let { displayName(it.machine) } ?: ""), null)
            return
        }
        if (answerOutcome(id, option) == Sent.FAILED) {
            waiting.value.firstOrNull { it.relay.id == id && !it.expired }?.let { showNotification(it, Texts.ANSWER_NOT_SENT) }
        }
    }

    /** Where the phone was when a decision was made, and how many place exits it had seen. */
    data class PlaceMark(val place: String?, val exits: Int)

    private fun placeMark() = here().let { PlaceMark(it, placeExits.exitsFrom(it)) }

    /** Opens a request on the card again from the relay's text: the core seals a request once. */
    private fun reopen(r: RelayRequest, keys: PhoneKeys) {
        if (waiting.value.none { it.relay.id == r.id }) return
        val again = runCatching { openRequest(keys, r.machine, r.id, r.sealed) }.getOrNull() ?: return
        waiting.update { list -> list.map { if (it.relay.id == r.id) it.copy(request = again) else it } }
    }

    /**
     * Seals and posts one reply, then records it. Returns false when the reply could not be
     * sealed or the machine stopped waiting. [userTapped]: the person answered; false for an
     * answer the app gives by itself, which waits out the rate-limit window (SPEC.md 8.1).
     */
    suspend fun reply(
        req: Request,
        r: RelayRequest,
        decision: Decision,
        outcome: String,
        allowed: Boolean,
        remember: Boolean = false,
        delaySecs: Int? = null,
        decidedAt: PlaceMark? = null,
        userTapped: Boolean = true,
    ): Boolean = send(req, r, decision, outcome, allowed, remember, delaySecs, decidedAt, userTapped) == Sent.POSTED

    /**
     * [reply], telling why a reply did not go. A request on the card whose reply did not go is
     * opened again from the relay's text, as the core seals a request once.
     */
    private suspend fun send(
        req: Request,
        r: RelayRequest,
        decision: Decision,
        outcome: String,
        allowed: Boolean,
        remember: Boolean = false,
        delaySecs: Int? = null,
        decidedAt: PlaceMark? = null,
        userTapped: Boolean = true,
    ): Sent {
        val mark = decidedAt ?: placeMark()
        val keys = phoneKeys() ?: return Sent.FAILED
        val needsRoot = allowed && req.items().isNotEmpty()
        val sealed = try {
            if (needsRoot) withRoot { root -> sealReply(root, keys, req, decision) } ?: run {
                _toasts.tryEmit(Toast(Texts.UNLOCK_TO_ANSWER)); return Sent.LOCKED
            } else sealReply(null, keys, req, decision)
        } catch (e: Exception) {
            dlog("seal failed: ${e.javaClass.simpleName}")
            reopen(r, keys)
            return Sent.FAILED
        }
        val (sent, unsure) = post(r, sealed, delaySecs, userTapped)
        when {
            sent == Sent.POSTED -> record(req, r, outcome, allowed, remember, mark)
            sent == Sent.GONE && unsure && allowed -> {
                // An earlier try may have reached the relay with only its response lost, so the
                // machine may have this answer: it is recorded as given (not remembered), so that
                // leaving the place locks its machine (fail closed). The card stops waiting.
                safe { store.closeRequest(r.id, "expired") }
                waiting.update { list -> list.map { if (it.relay.id == r.id) it.copy(expired = true) else it } }
                Notify.cancel(context, r.id)
                record(req, r, outcome, allowed, remember = false, mark = mark)
            }
            sent == Sent.FAILED -> reopen(r, keys)
        }
        return sent
    }

    /**
     * Records an answer the relay took (or may have taken): usage, the day, and the place the
     * machine's allowance came from.
     */
    private suspend fun record(req: Request, r: RelayRequest, outcome: String, allowed: Boolean, remember: Boolean, mark: PlaceMark) {
        // A place left while this was on its way: the day did not begin there after all, but the
        // reply carried `trusted`, so the allowance still came from there.
        val leftBefore = mark.place != null && placeExits.exitsFrom(mark.place) != mark.exits
        safe { store.answered(req, outcome, allowed, remember, mark.place, leftBefore, offset()) }?.let { result ->
            if (result.firstOfDay) scope.launch { firstApprovalOfDay() }
        }
        refreshState()
        scheduleUpload(10_000)
        // Read once the allowance is in `local`: an exit from here on finds it and locks the
        // machine itself. An exit before it could not, and a lock it sent may have reached the
        // machine before this answer did (SPEC.md 11.9).
        if (allowed && mark.place != null && placeExits.exitsFrom(mark.place) != mark.exits) {
            // Its own lock only when it set no allowance there ("Allow once"): an allowance's lock
            // that did not go is sent again at the next exit, fix or start, not at once.
            if (!placeExits.lockAt(mark.place, r.machine)) machine(r.machine)?.let { lock(it, "place") }
        } else if (allowed && mark.place != null) {
            // The geofences may have missed leaving the place this was decided at.
            scope.launch { checkPlaceByFix(BACKGROUND_FIX_GAP_MS) }
        }
    }

    /** The time a reply may still go, on this phone's clock. */
    private fun deadline(r: RelayRequest): Long = waiting.value.firstOrNull { it.relay.id == r.id }?.deadline
        ?: Answers.deadline(System.currentTimeMillis(), r.created, r.expires)

    /**
     * Posts a reply with the retries of SPEC.md 8.5, until the request's deadline. Also tells
     * whether a try before the last may have reached the relay (no answer, or a `5xx`): a
     * later `404 gone` may then be the relay saying it already has it.
     */
    private suspend fun post(r: RelayRequest, sealed: String, delaySecs: Int?, userTapped: Boolean): Pair<Sent, Boolean> {
        val backoff = listOf(1_000L, 2_000L, 4_000L)
        var attempt = 0
        var unsure = false
        val until = deadline(r)
        while (System.currentTimeMillis() < until) {
            // A `Retry-After` the relay gave: no try before then (SPEC.md 8.1).
            var comeBack = 0L
            try {
                relay.reply(r.id, sealed, delaySecs, userTapped)
                relayOk()
                return Sent.POSTED to unsure
            } catch (e: RelayException) {
                if (e.code == "gone") {
                    safe { store.closeRequest(r.id, "expired") }
                    waiting.update { list -> list.map { if (it.relay.id == r.id) it.copy(expired = true) else it } }
                    Notify.cancel(context, r.id)
                    return Sent.GONE to unsure
                }
                if (e is RateLimitedException || e.status in 400..499) { relayFailed(e); return Sent.FAILED to unsure }
                relayFailed(e)
                unsure = true
                if (e is UnavailableException) comeBack = e.until - System.currentTimeMillis()
            } catch (e: IOException) {
                relayFailed(e)
                unsure = true
            }
            delay(maxOf(backoff.getOrElse(attempt) { 10_000L }, comeBack).coerceAtMost(maxOf(0, until - System.currentTimeMillis())))
            attempt++
        }
        return Sent.GONE to unsure
    }

    // ---------- levels 2 and 3 ----------

    /** A wrong number: refuse with `no_match` and hold the machine for an hour. */
    suspend fun wrongNumber(w: Waiting) {
        answerCard(w) { c -> send(c.request, c.relay, Decision.Refuse(RefuseReason.NO_MATCH), "denied", allowed = false) }
        applyLocal(LocalEvent.SetHold(Hold(w.machine.key, (clockNow() + 3_600_000).toULong())))
        waiting.update { list -> list.filter { it.relay.id != w.relay.id } }
    }

    fun releaseHold(machine: String) = applyLocal(LocalEvent.ClearHold(machine))

    /** Denies a sensitive request (Deny, "I don't see a number"). */
    suspend fun deny(w: Waiting) {
        answerCard(w) { c -> send(c.request, c.relay, Decision.Deny, "denied", allowed = false) }
        waiting.update { list -> list.filter { it.relay.id != w.relay.id } }
        Notify.cancel(context, w.relay.id)
    }

    /** Refuses a sensitive request for a reason (no biometrics, unsupported). */
    suspend fun refuse(w: Waiting, err: RefuseReason) {
        answerCard(w) { c -> send(c.request, c.relay, Decision.Refuse(err), "denied", allowed = false) }
        waiting.update { list -> list.filter { it.relay.id != w.relay.id } }
        Notify.cancel(context, w.relay.id)
    }

    /** The level 3 delay in seconds (shortened only in debug builds that ask for it). */
    fun delaySecs(verdictDelay: Int): Int = Delays.shortened(verdictDelay, testDelaySecs())

    /** The shortened level 3 delay a debug build asks for; 0 in release builds. */
    private fun testDelaySecs(): Int = if (BuildConfig.DEBUG) BuildConfig.TEST_DELAY_SECS else 0

    /**
     * After biometrics: answer a level 2 or 3 request. `unseal` signs the plan, with the
     * not-before time two hours on away from a trusted place.
     */
    suspend fun confirmSensitive(w: Waiting): Boolean {
        // One reading of the place, for both the delay and the reply.
        val place = placeKind()
        val lifted = place == PlaceKind.TRUSTED && placeSettled()
        return when (w.verdict.kind) {
            RequestKind.UNSEAL -> {
                val delay = Delays.atConfirm(w.verdict.delaySecs.toInt(), w.verdict.level.toInt(), lifted, testDelaySecs())
                val notBefore = clockNow() + delay * 1000L
                val ok = answerCard(w) { c ->
                    send(c.request, c.relay, Decision.Plan(place, notBefore.toULong()), "confirmed", allowed = true,
                        delaySecs = if (delay > 0) delay else null)
                } == Sent.POSTED
                if (ok) {
                    val plan = w.plan ?: w.request.plan()
                    applyLocal(LocalEvent.PutPlan(PlanApprovalRecord(
                        machine = w.machine.key, requestId = w.relay.id, planHash = plan?.hash ?: "",
                        items = plan?.items?.map { PlanItemRecord(it.kind, it.name, it.purpose, it.id) } ?: emptyList(),
                        keys = plan?.items?.mapNotNull { i -> if (i.purpose != null && i.id != null) KeyRefRecord(i.purpose!!, i.id!!) else null }?.distinct() ?: emptyList(),
                        notBefore = notBefore.toULong(), state = if (delay > 0) "delayed" else "approved",
                        delayId = if (delay > 0) w.relay.id else null, all = plan?.all ?: false,
                    )))
                    if (delay > 0) {
                        applyLocal(LocalEvent.PutDelayed(DelayedAction(
                            id = w.relay.id, what = "unseal_all", machine = w.machine.key,
                            releaseAt = notBefore.toULong(), expires = (notBefore + 900_000).toULong(),
                            state = "waiting", cancelledBy = null, started = System.currentTimeMillis().toULong(),
                        )))
                        scope.launch { sendNotice("unseal_all", "pending", w.machine.key, w.relay.id, notBefore) }
                    }
                    waiting.update { list -> list.filter { it.relay.id != w.relay.id } }
                    Notify.cancel(context, w.relay.id)
                }
                ok
            }
            RequestKind.KEYS -> {
                val ok = answerCard(w) { c -> send(c.request, c.relay, Decision.Once(place), "confirmed", allowed = true) } == Sent.POSTED
                if (ok) { waiting.update { list -> list.filter { it.relay.id != w.relay.id } }; Notify.cancel(context, w.relay.id) }
                ok
            }
            else -> {
                // rewrap and old_words need a change of words in progress (not built yet).
                refuse(w, RefuseReason.UNSUPPORTED); false
            }
        }
    }

    // ---------- delayed approvals (SPEC.md 11.23) ----------

    /** Returns whether the relay's list was fetched. Main-safe: the store is read off the main thread. */
    suspend fun refreshDelayed(): Boolean = withContext(Dispatchers.Default) { refreshDelayedHere() == null }

    /** Null when the relay's list was fetched; otherwise why not. */
    private suspend fun refreshDelayedHere(): Exception? {
        if (phoneKeys() == null) return RelayException(0, "no_keys")
        val list = try { relay.listDelayed() } catch (e: CancellationException) { throw e } catch (e: Exception) { return e }
        for (d in list) {
            val mine = local.value.delayed.firstOrNull { it.id == d.id }
            if (mine == null) {
                startingDelayed.fromRelay(d, stored = { id -> local.value.delayed.any { it.id == id } }) {
                    applyLocal(LocalEvent.PutDelayed(it))
                }
            } else if (Plans.takesRelayState(mine, d.state)) {
                // An end stays (SPEC.md 11.23): this list may have been read before it.
                if (d.state == "cancelled") delayedCancelled(d.id, d.by)
                else applyLocal(LocalEvent.PutDelayed(mine.copy(state = d.state)))
            } else if (Plans.cancelAgain(mine, d.state)) {
                // Cancelled here while the relay did not answer: it still holds the record. Not
                // tapped now, so the rate-limit window holds it back too.
                Plans.resendCancel(d.id, cancelResends) { relay.cancelDelayed(d.id, userTapped = false) }
            }
        }
        // However the cancel arrived (socket, push, this list), its plan hands out no keys.
        for (p in Plans.toCancel(local.value.plans, local.value.delayed)) applyLocal(LocalEvent.PutPlan(p.copy(state = "cancelled")))
        // A place this install announced, whose two hours are over with no cancel: confirm it,
        // once ([confirmPlace]).
        for (d in list.filter { it.state == "released" }) confirmPlace(d.id)
        // Records the relay no longer has: fetched by the machine, finished or expired.
        val ids = list.map { it.id }.toSet()
        for (d in local.value.delayed) {
            if (d.id in ids || System.currentTimeMillis() <= d.releaseAt.toLong()) continue
            // A machine's record leaves when the machine fetches it; a phone-only one leaves
            // only when this phone finishes it or it expires, so a missing one is gone, also
            // after the list said `released`.
            if (d.machine == null && (d.state == "waiting" || d.state == "released")) {
                applyLocal(LocalEvent.PutDelayed(d.copy(state = "gone")))
                takeBackReady(d.id)
            } else if (d.machine != null && d.state == "waiting") {
                applyLocal(LocalEvent.PutDelayed(d.copy(state = "released")))
            }
        }
        delayedTick.value = System.currentTimeMillis()
        return null
    }

    /**
     * A delayed approval was cancelled elsewhere: record it, close its plan, and when a
     * computer cancelled it, tell every machine (SPEC.md 11.23).
     */
    private suspend fun delayedCancelled(id: String, by: String?) {
        val d = local.value.delayed.firstOrNull { it.id == id }
        if (d != null && d.state != "cancelled") {
            applyLocal(LocalEvent.PutDelayed(d.copy(state = "cancelled", cancelledBy = by)))
            if (by != null && by != "phone" && d.what != Texts.PLACE) scope.launch { sendNotice(d.what, "cancelled", d.machine, id, d.releaseAt.toLong()) }
        }
        untrustCancelled(id)
        takeBackReady(id)
        for (p in local.value.plans.filter { it.delayId == id && it.state != "cancelled" }) {
            applyLocal(LocalEvent.PutPlan(p.copy(state = "cancelled")))
        }
        delayedTick.value = System.currentTimeMillis()
    }

    /**
     * Cancel needs no biometrics: stopping is always allowed. The cancel is recorded here
     * whatever the relay answers; one the relay did not get is sent again from its list
     * ([refreshDelayed]). Returns whether the relay took it.
     */
    suspend fun cancelDelayed(id: String): Boolean = withContext(Dispatchers.Default) {
        val d = local.value.delayed.firstOrNull { it.id == id }
        val failed = Plans.cancelFromPhone(relayCancel = { relay.cancelDelayed(id) }) {
            val (mine, plans) = Plans.cancelledHere(local.value.delayed, local.value.plans, id)
            mine?.let { applyLocal(LocalEvent.PutDelayed(it)) }
            for (p in plans) applyLocal(LocalEvent.PutPlan(p))
            takeBackReady(id)
            delayedTick.value = System.currentTimeMillis()
        }
        untrustCancelled(id)
        failed?.let { relayFailed(it) }
        if (d?.what != Texts.PLACE) scope.launch { sendNotice(d?.what ?: "unseal_all", "cancelled", d?.machine, id, d?.releaseAt?.toLong()) }
        failed == null
    }

    // ---------- trusting a place (SPEC.md 11.9) ----------

    /**
     * Trusts [place] (learned, or "Trust where I am now"). Its comforts start at once; it lifts the
     * level 3 delay only after two hours, announced to every paired computer and install through
     * a delayed record on the relay that any of them can cancel ("Run: sealctl cancel"), and only
     * once the relay confirms nobody did. Returns whether the relay took the announcement; when
     * not, the place stays unconfirmed and its row offers to announce it again.
     */
    suspend fun trustPlace(place: TrustedPlace): Boolean = withContext(NonCancellable) {
        apply(Event.AddPlace(place.copy(trustId = randomId(), trustFrom = 0u, trustedAt = 0u)), upload = true)
        announceTrust(place.id)
    }

    /** Announces trusting the place [placeId] (again, with a new record when the last one ended). */
    suspend fun announceTrust(placeId: String): Boolean = withContext(Dispatchers.Default + NonCancellable) {
        val place = state.value.places.firstOrNull { it.id == placeId && !it.deleted } ?: return@withContext false
        if (place.trustedAt != 0uL) return@withContext true
        val id = place.trustId?.takeIf { old -> local.value.delayed.none { it.id == old } } ?: randomId()
        if (id != place.trustId) apply(Event.AddPlace(place.copy(trustId = id, trustFrom = 0u)), upload = true)
        try {
            val started = System.currentTimeMillis()
            val action = startingDelayed.start(id, add = { relay.addDelayed(id, delaySecs(Delays.LEVEL3_SECS)) }) { d ->
                DelayedAction(id, Texts.PLACE, null, d.releaseAt.toULong(), d.expires.toULong(), "waiting", null, started.toULong(),
                    reason = Texts.PLACE, reasonPlace = place.name)
                    .also { applyLocal(LocalEvent.PutDelayed(it)) }
            }
            state.value.places.firstOrNull { it.id == placeId && !it.deleted }?.let {
                apply(Event.AddPlace(it.copy(trustFrom = action.releaseAt)), upload = true)
            }
            // The alarm at its end asks the relay, which confirms it (SPEC.md 10.2).
            Ready.schedule(id, Texts.PLACE, action.releaseAt.toLong())
            true
        } catch (e: Exception) {
            relayFailed(e)
            false
        }
    }

    /** The relay says nobody cancelled trusting the place in two hours: it now lifts the delay. */
    private suspend fun confirmPlace(id: String) {
        // Only while its record is waiting or released here and the place is not confirmed yet,
        // one at a time: a confirmed one is never asked about again, so a later `404 gone` never
        // replaces "finished" (SPEC.md 11.9, 11.23).
        if (state.value.places.any { it.trustId == id && !it.deleted && it.trustedAt != 0uL }) return
        placeConfirms.confirm(id, stored = { local.value.delayed.firstOrNull { it.id == id } }) { confirmPlaceNow(id) }
    }

    private suspend fun confirmPlaceNow(id: String) {
        try {
            relay.finishDelayed(id)
        } catch (e: RelayException) {
            when {
                e.code == "cancelled" -> delayedCancelled(id, e.body.strOrNull("by"))
                // Gone, or another answer that will not change: not asked again; the row offers Confirm again.
                e.code == "gone" || CancelResends.isFinal(e) -> {
                    local.value.delayed.firstOrNull { it.id == id }?.let { applyLocal(LocalEvent.PutDelayed(it.copy(state = "gone"))) }
                    takeBackReady(id)
                }
            }
            return
        } catch (e: IOException) {
            return
        }
        local.value.delayed.firstOrNull { it.id == id }?.let { applyLocal(LocalEvent.PutDelayed(it.copy(state = "finished"))) }
        takeBackReady(id)
        state.value.places.firstOrNull { it.trustId == id && !it.deleted }?.let {
            apply(Event.AddPlace(it.copy(trustedAt = clockNow().toULong())), upload = true)
        }
    }

    /** Trusting a place was cancelled (here, from a computer or another install): it is not trusted. */
    private suspend fun untrustCancelled(id: String) {
        val place = state.value.places.firstOrNull { it.trustId == id && !it.deleted && it.trustedAt == 0uL } ?: return
        apply(Event.RemovePlace(place.id), upload = true)
        monitorPlaces()
    }

    /** Removes [place]; trusting it that is still announced is cancelled with it (SPEC.md 11.9). */
    suspend fun removePlace(place: TrustedPlace) {
        apply(Event.RemovePlace(place.id), upload = true)
        val pending = place.trustId?.takeIf { place.trustedAt == 0uL }
            ?.let { id -> local.value.delayed.firstOrNull { it.id == id && (it.state == "waiting" || it.state == "released") } }
        if (pending != null) cancelDelayed(pending.id)
        monitorPlaces()
    }

    /**
     * An action on the phone that ended (cancelled, finished, gone): no "Ready" alarm or note
     * for it (SPEC.md 11.23).
     */
    private fun takeBackReady(id: String) {
        Notify.cancel(context, Ready.tag(id))
        Ready.cancel(id)
        // Before alarms, a WorkManager job posted the note: one left from then goes too.
        runCatching { WorkManager.getInstance(context).cancelUniqueWork("release-$id") }
    }

    /**
     * The action on the phone of kind [what] still waiting or ready on this install (or, with
     * [Texts.OTHER_DEVICE], one another install started): its screen is shown instead of a start.
     */
    fun runningAction(what: String, now: Long = System.currentTimeMillis()): DelayedAction? =
        runningPhoneAction(local.value.delayed, what, now.toULong())

    /**
     * Starts a level 3 action on the phone: null (go ahead now) at a trusted place, else the
     * delayed record the relay keeps. One of the same kind still waiting or ready is returned
     * instead of starting another, and starts of one kind are taken one at a time, so a second tap, or a
     * second screen, never registers a second delay (SPEC.md 11.23).
     */
    suspend fun startPhoneAction(what: String): DelayedAction? = phoneStarts.start(what, running = { runningAction(what) }) begin@{
        freshClockAtHandAddedPlace()
        if (delayLifted()) return@begin null
        val delay = delaySecs(Delays.LEVEL3_SECS)
        val id = randomId()
        val started = System.currentTimeMillis()
        // Why it waits, kept for its screen (SPEC.md 11.23).
        val reason = delayReasonNow()
        val inside = herePlace()?.takeIf { reason == DelayReason.UNSETTLED }
        // Not cancelled with the screen that asked: a record the relay has is always stored.
        val action = withContext(NonCancellable) { startingDelayed.start(id, add = { relay.addDelayed(id, delay) }) { d ->
            DelayedAction(id, what, null, d.releaseAt.toULong(), d.expires.toULong(), "waiting", null, started.toULong(),
                reason = delayReasonCode(reason), reasonPlace = inside?.name, reasonUntil = inside?.let { placeSettlesAt(it) } ?: 0u)
                .also { applyLocal(LocalEvent.PutDelayed(it)) }
        } }
        val at = action.releaseAt.toLong()
        Ready.schedule(id, what, at)
        scope.launch { sendNotice(what, "pending", null, id, at) }
        action
    }

    /**
     * The alarm at the end of [id]'s delay (SPEC.md 10.2): a cancel from a computer may not
     * have reached this phone yet, so the relay is asked first, then "Ready" is posted, until
     * the action expires. Without an answer in time it is posted all the same: `finish` asks
     * the relay again before anything happens.
     */
    suspend fun readyAlarm(id: String) {
        withTimeoutOrNull(8_000) { refreshDelayed() }
        val d = local.value.delayed.firstOrNull { it.id == id } ?: return
        val now = System.currentTimeMillis()
        val phase = delayPhase(d, now.toULong())
        // An alarm never fires early; the phone's clock set back since it was set may make it look so.
        if (!Ready.isOwn(d) || (phase != DelayPhase.READY && phase != DelayPhase.WAITING)) return
        Notify.show(context, Notify.SENSITIVE, Ready.tag(id), Texts.ready(d.what), Texts.readyNote(d.expires.toLong()),
            timeoutMs = d.expires.toLong() - now, screen = "delayed:$id")
    }

    /**
     * Sets the "Ready" alarms again: alarms do not survive a reboot or a force stop, and one set
     * while exact alarms were not allowed is made exact once they are (SPEC.md 10.2). After a
     * reboot ([afterBoot]) the note of an action already ready is posted again.
     */
    suspend fun restoreReadyAlarms(afterBoot: Boolean) {
        // Before alarms, WorkManager jobs posted the note: none is left to post it twice.
        for (d in local.value.delayed.filter(Ready::isOwn)) runCatching { WorkManager.getInstance(context).cancelUniqueWork("release-${d.id}") }
        val due = Ready.restore(local.value.delayed, System.currentTimeMillis())
        if (afterBoot) for (id in due) readyAlarm(id)
    }

    /** After the wait and biometrics again: the relay must answer `finish` with 200. */
    suspend fun finishPhoneAction(id: String): String? = try {
        relay.finishDelayed(id)
        local.value.delayed.firstOrNull { it.id == id }?.let { applyLocal(LocalEvent.PutDelayed(it.copy(state = "finished"))) }
        takeBackReady(id)
        null
    } catch (e: RelayException) {
        when (e.code) {
            "cancelled" -> {
                local.value.delayed.firstOrNull { it.id == id }?.let {
                    applyLocal(LocalEvent.PutDelayed(it.copy(state = "cancelled", cancelledBy = e.body.strOrNull("by"))))
                }
                takeBackReady(id)
                "cancelled:" + (e.body.strOrNull("by") ?: "")
            }
            "too_early" -> "too_early"
            "gone" -> {
                // Terminal: the relay no longer has it (it expired). Record that, so the screen
                // offers a new start instead of a Finish that can only get `gone` again.
                local.value.delayed.firstOrNull { it.id == id }?.let { applyLocal(LocalEvent.PutDelayed(it.copy(state = "gone"))) }
                takeBackReady(id)
                "gone"
            }
            else -> "relay"
        }
    } catch (e: IOException) {
        "relay"
    }

    /**
     * A sealed `notice` to every paired machine (SPEC.md 9.6). Sent by the app, not tapped: the
     * rate-limit window and a `Retry-After` hold it back, and one the relay did not take waits in
     * the outbox.
     */
    suspend fun sendNotice(what: String, st: String, machine: String?, delayId: String?, at: Long?, done: Int = 0, failed: Int = 0, skipped: Int = 0) {
        val keys = phoneKeys() ?: return
        val report = if (st == "done") com.sealctl.core.NoticeReport(done.toULong(), failed.toULong(), skipped.toULong(), emptyList()) else null
        val name = machine?.let { machine(it)?.name }
        for (m in liveMachines()) {
            if (m.boxKey.isEmpty()) continue
            val msg = message(m.key, MessageKind.Notice(Notice(what, st, name, delayId, at?.toULong(), report)))
            val sealed = runCatching { sealMachineMessage(keys, m.key, m.boxKey, msg) }.getOrNull() ?: continue
            outbox.send(Outgoing(randomId(), m.key, sealed, lock = false, made = msg.time.toLong()), userTapped = false)
        }
    }

    /**
     * A message to [machine], stamped on the corrected clock (SPEC.md 8.1): the machine ignores
     * a lock made over a minute before its session opened, so a phone clock that is behind
     * would make its locks look old.
     */
    @androidx.annotation.VisibleForTesting
    internal fun message(machine: String, kind: MessageKind): MachineMessage =
        MachineMessage(1u, clockNow().toULong(), nextSeq(machine), kind)

    private fun nextSeq(machine: String): ULong = safe { store.nextMessageSeq(machine) } ?: clockNow().toULong()

    /** Sends the locks and notices that wait, when their wait is over. */
    suspend fun flushOutbox() {
        if (phoneKeys() == null) return
        outbox.flush()
    }

    /** Locks and notices waiting for the relay, oldest first. */
    internal fun outboxPending(): List<Outgoing> = outbox.pending()

    /** The outbox asks to be flushed in [ms]: a timer while this process lives, and a job for after it. */
    private fun wakeOutbox(ms: Long) {
        val wait = maxOf(0, ms)
        synchronized(this) {
            outboxTimer?.cancel()
            outboxTimer = scope.launch {
                delay(wait)
                flushOutbox()
            }
        }
        scheduleOutboxWork(wait)
    }

    // ---------- machines ----------

    /**
     * Sends a lock to a machine; the relay holds it up to 24 hours. [userTapped]: the person
     * tapped Lock (or Unpair, Delete); a lock the app sends by itself, such as on leaving a
     * place, waits out the rate-limit window and is sent again later (SPEC.md 8.1, 11.9).
     */
    suspend fun lock(machine: Machine, reason: String = "phone", userTapped: Boolean = false): Boolean =
        lockOutcome(machine, reason, userTapped, grant = null) == Outbox.Result.SENT

    /**
     * [lock], telling whether the relay took it now, or it waits in the outbox (no answer, a
     * `5xx`, a `Retry-After`, the rate-limit window) to be sent again, or it was refused. [grant]:
     * the allowance a place's lock is for, recorded as locked when a queued lock goes.
     */
    private suspend fun lockOutcome(machine: Machine, reason: String, userTapped: Boolean, grant: GrantRecord?): Outbox.Result {
        lockSender?.let { return if (it(machine, reason)) Outbox.Result.SENT else Outbox.Result.REFUSED }
        val keys = phoneKeys() ?: return Outbox.Result.REFUSED
        if (machine.boxKey.isEmpty()) return Outbox.Result.REFUSED
        val msg = message(machine.key, MessageKind.Lock(reason))
        val sealed = runCatching { sealMachineMessage(keys, machine.key, machine.boxKey, msg) }.getOrNull() ?: return Outbox.Result.REFUSED
        val result = outbox.send(Outgoing(randomId(), machine.key, sealed, lock = true, made = msg.time.toLong(), grant = grant), userTapped)
        // The card shows "Locking…" until a status answers it, sent or queued (SPEC.md 11.8).
        if (result != Outbox.Result.REFUSED) updateMarks {
            LockMarks.sent(it, machine.key, msg.time.toLong(), if (result == Outbox.Result.SENT) System.currentTimeMillis() else 0)
        }
        return result
    }

    private fun updateMarks(change: (Map<String, LockMark>) -> Map<String, LockMark>) {
        val before = lockMarks.value
        val after = lockMarks.updateAndGet(change)
        if (after != before) relayPrefs.edit().putString(LOCK_MARKS, LockMarks.encode(after)).apply()
    }

    /** A status [machine] made: it may answer a lock this phone sent (SPEC.md 11.8). */
    private fun statusSeen(machine: String, st: com.sealctl.core.MachineStatus) {
        val session = st.state ?: return
        updateMarks { LockMarks.status(it, machine, st.time.toLong(), session.session == "open") }
    }

    /** Lock all, tapped by the person. */
    suspend fun lockAll(): Int = withContext(Dispatchers.Default) {
        var n = 0
        for (m in liveMachines()) if (MachineView.of(m, this@Engine).state == com.sealctl.designsystem.MachineState.Open && lock(m, userTapped = true)) n++
        n
    }

    suspend fun unpair(machine: Machine): Boolean {
        lock(machine, userTapped = true)
        return try {
            relay.removeMachine(machine.key)
            apply(Event.UnpairMachine(machine.key), upload = true)
            true
        } catch (e: Exception) {
            relayFailed(e); false
        }
    }

    /** Main-safe, like [refreshStatus] and [refreshDelayed]: screens call them while on show. */
    suspend fun refreshMachines() { refreshMachinesHere() }

    /** Null when the relay's list was fetched; otherwise why not. */
    private suspend fun refreshMachinesHere(): Exception? = withContext(Dispatchers.Default) {
        val list = try { relay.machines() } catch (e: CancellationException) { throw e } catch (e: Exception) { return@withContext e }
        apply(Event.MachinesListed(list.map { MachineSeen(it.machine, it.lastSeen?.toULong()) }))
        val keys = list.map { it.machine }.toSet()
        relayMachines.value = keys
        // A machine that unpaired itself (`sealctl unseal --all`, `sealctl unpair`) leaves the
        // list; while leaving, the rows stay to show "Handed back".
        if (local.value.leaveStep == 0u) {
            for (m in liveMachines().filter { it.key !in keys }) apply(Event.UnpairMachine(m.key))
        }
        null
    }

    /**
     * One check of Leave sealctl's "Hand back each computer" (SPEC.md 11.22 step 2): the paired
     * machines, then the delayed records. Null when both were fetched; otherwise the error,
     * which paces the next check ([PollBackoff]).
     */
    suspend fun refreshHandBack(): Exception? =
        refreshMachinesHere() ?: withContext(Dispatchers.Default) { refreshDelayedHere() }

    /** Machines the relay lists as paired, for Leave sealctl (SPEC.md 11.22 step 2). */
    val relayMachines = MutableStateFlow<Set<String>?>(null)

    suspend fun refreshStatus(): Unit = withContext(Dispatchers.Default) {
        val keys = phoneKeys() ?: return@withContext
        val list = runCatching { relay.status() }.getOrNull() ?: return@withContext
        for (s in list) {
            if (machine(s.machine) == null) continue
            val st = runCatching { openMachineStatus(keys, s.machine, s.sealed) }.getOrNull() ?: continue
            safe { store.applyStatus(s.machine, st, offset()) }
            statusSeen(s.machine, st)
        }
        val now = clockNow()
        updateMarks { LockMarks.pruned(it, now) { key -> machine(key) != null } }
        refreshState()
    }

    // ---------- pairing (SPEC.md 11.5) ----------

    sealed class PairError(val text: String) {
        class Message(text: String) : PairError(text)
    }

    /** Parses a scanned or typed code; returns the offer or the error text of 11.20. */
    fun parseOffer(text: String): Result<PairingOffer> = runCatching { PairingOffer.parse(text.trim()) }.fold(
        onSuccess = { offer ->
            if (offer.relayOrigin().trimEnd('/') != relay.baseUrl.trimEnd('/')) {
                Result.failure(Exception(Texts.otherRelay(offer.relayOrigin(), relay.host)))
            } else Result.success(offer)
        },
        onFailure = { e ->
            Result.failure(Exception(when (e) {
                is com.sealctl.core.CoreException.Expired -> Texts.CODE_EXPIRED
                is com.sealctl.core.CoreException.NewerVersion -> Texts.NEWER_VERSION
                else -> Texts.NOT_A_CODE
            }))
        },
    )

    /** Registers the machine with the relay after biometrics. */
    suspend fun pair(offer: PairingOffer, replaces: String?): Result<Machine> {
        val keys = phoneKeys() ?: return Result.failure(Exception(Texts.UNLOCK_TO_ANSWER))
        val proof = pairingProof(keys, offer)
        return try {
            relay.addMachine(offer.machineKey(), offer.name(), offer.os(), offer.model(), proof)
            val m = Machine(
                key = offer.machineKey(), boxKey = offer.machineBoxKey(), name = offer.name(), os = offer.os(),
                model = offer.model(), hint = offer.hint(), pairedAt = System.currentTimeMillis().toULong(),
                nickname = null, lastSeen = System.currentTimeMillis().toULong(), lastStatus = null, tagShown = false,
                flagged = false, relay = offer.relayOrigin(), updated = 0u, deleted = false,
            )
            apply(Event.PairMachine(m, replaces), upload = true)
            if (replaces != null) runCatching { relay.removeMachine(replaces) }
            Result.success(m)
        } catch (e: RelayException) {
            Result.failure(Exception(when {
                e.code == "too_many_machines" -> Texts.TOO_MANY
                e.status == 402 -> Texts.LICENCE_REQUIRED
                else -> Texts.relayError(e.code)
            }))
        } catch (e: IOException) {
            Result.failure(Exception(Texts.RELAY_DOWN))
        }
    }

    // ---------- sync (SPEC.md 6.5) ----------

    fun scheduleUpload(delayMs: Long) {
        uploadJob?.cancel()
        uploadJob = scope.launch {
            if (delayMs > 0) delay(delayMs)
            upload()
        }
    }

    suspend fun upload(): Boolean {
        if (!state.value.settings.relayBackup || phase.value !is Phase.Ready && phase.value !is Phase.Onboarding) return false
        repeat(3) {
            val blob = withRoot { root -> stateSeal(root, store.stateForUpload()) } ?: return false
            try {
                val rev = relay.putState(local.value.stateRev.toLong(), blob)
                applyLocal(LocalEvent.Synced(rev.toULong(), uploaded = true))
                return true
            } catch (e: ConflictException) {
                if (!download()) return false
            } catch (e: Exception) {
                relayFailed(e); return false
            }
        }
        return false
    }

    /** Downloads and merges the relay state. */
    suspend fun download(): Boolean {
        if (phoneKeys() == null) return false
        return try {
            val (rev, blob) = relay.getState()
            if (blob != null) {
                val remote = withRoot { root -> decodeState(stateOpen(root, blob)) } ?: return false
                apply(Event.MergeRemote(remote))
            }
            applyLocal(LocalEvent.Synced(rev.toULong(), uploaded = false))
            true
        } catch (e: Exception) {
            relayFailed(e); false
        }
    }

    // ---------- push (SPEC.md 8.2, 10.2) ----------

    fun deviceId(): String {
        val d = local.value.device
        if (d.deviceId.isNotEmpty()) return d.deviceId
        val id = randomId()
        applyLocal(LocalEvent.SetDevice(DeviceInfo(id, null, "fcm", false, 0u)))
        return id
    }

    /**
     * Registers this install's FCM token. Not once Leave sealctl has reached its deletion step:
     * that would put this phone back on the relay (SPEC.md 11.22).
     */
    suspend fun registerPush(token: String? = null) {
        if (!BuildConfig.HAS_FIREBASE || relayDataDeleted || phoneKeys() == null) return
        val t = token ?: runCatching { Push.token() }.getOrNull() ?: return
        val id = deviceId()
        try {
            relay.putPush(id, t)
            applyLocal(LocalEvent.SetDevice(DeviceInfo(id, t, "fcm", false, System.currentTimeMillis().toULong())))
        } catch (e: Exception) {
            relayFailed(e)
        }
    }

    fun onPush(type: String, id: String?, expires: Long) {
        scope.launch {
            when (type) {
                "request" -> catchUp(fromPush = true)
                "test" -> Notify.show(context, Notify.REQUESTS, "test", Texts.TEST_PUSH, null, timeoutMs = 60_000)
                "delayed" -> {
                    refreshDelayed()
                    // A phone-only delay another install started is named as such (SPEC.md 10.1).
                    val d = local.value.delayed.firstOrNull { it.id == id }
                    val (title, body) = Texts.delayedNote(d?.what, d?.releaseAt?.toLong() ?: expires)
                    Notify.show(context, Notify.SENSITIVE, "delayed-$id", title, body, screen = "delayed:$id")
                }
                "cancelled" -> {
                    refreshDelayed()
                    Notify.show(context, Notify.SENSITIVE, "cancelled-$id", Texts.CANCELLED_TITLE, Texts.CANCELLED_BODY)
                }
            }
        }
    }

    // ---------- places (SPEC.md 11.9) ----------

    private suspend fun firstApprovalOfDay() {
        val fix = locate() ?: return
        outsideByFix(fix)
        val c = safe {
            store.placeSample(LocationSample(fix.lat, fix.lon, fix.accuracy, fix.time.toULong()), offset())
        }
        refreshState()
        if (c != null) {
            placeOffer.value = c
            Notify.show(context, Notify.PLACES, "place-${c.id}", Texts.PLACE_LEARNED, null, screen = "place")
        }
    }

    /**
     * Registers the geofences again: at app start, boot and update, after a change of places,
     * and at the first foreground after location "Allow all the time" was given. Without them
     * no place counts, so none is kept.
     */
    suspend fun monitorPlaces() {
        fencesOn = places.monitor(state.value.places.filter { !it.deleted }.map { Fence(it.id, it.lat, it.lon, it.radius.toFloat()) })
        if (!fencesOn) {
            forgetPlace()
            // Nothing watches the edges now (no permission, location off, no registration).
            lockUnwatched()
        }
    }

    /**
     * After a restart of the process: the place the phone was inside, while the geofences that
     * would have reported leaving it are still registered (SPEC.md 11.9). Before [monitorPlaces]
     * registers them again, which sends an enter anyway when the phone is inside.
     */
    private fun restorePlace() {
        currentPlace.value = PlaceMemory.restore(
            placeMemory.saved(), PlaceMemory.bootCount(context), places.registrationAlive(),
            location() == LocationAccess.ALWAYS, state.value.places.filter { !it.deleted }.map { it.id },
        )
        if (currentPlace.value == null) placeMemory.clear()
    }

    private fun forgetPlace() {
        currentPlace.value = null
        placeMemory.clear()
    }

    /**
     * Location was turned off: the geofences are gone, so no place counts until they are back,
     * and leaving one would go unnoticed: the machines allowed at one are locked (SPEC.md 11.9).
     */
    fun onPlacesUnavailable() {
        scope.launch {
            fencesOn = false
            forgetPlace()
            lockUnwatched()
        }
    }

    /**
     * A geofence transition. An exit, including the geofences' initial exit for a place the
     * phone is outside when they are registered, locks every machine whose allowance came from
     * that place, wherever its day began.
     */
    fun onPlaceTransition(ids: List<String>, entered: Boolean) {
        scope.launch {
            if (entered) {
                currentPlace.value = ids.firstOrNull()
                ids.firstOrNull()?.let(placeMemory::save)
                return@launch
            }
            left(ids)
        }
    }

    /**
     * The phone is not inside these places: an exit, or a fix that shows it. The place stops
     * counting, an answer decided there and still on its way locks its machine once posted, and
     * every machine allowed there is locked (SPEC.md 11.9).
     */
    private suspend fun left(ids: List<String>) {
        if (ids.isEmpty()) return
        if (currentPlace.value in ids) forgetPlace()
        val locked = placeExits.left(ids)
        for (id in ids) {
            val place = state.value.places.firstOrNull { it.id == id } ?: continue
            val names = locked.filter { it.first.placeId == id }.map { displayName(it.second) }
            if (names.isNotEmpty()) Notify.show(context, Notify.PLACES, "left-$id", Texts.leftPlace(place.name, names.joinToString()), null)
        }
    }

    /**
     * The phone can no longer notice leaving a place: location "Allow all the time" taken away,
     * location turned off, or the geofences not registered. A machine allowed at a trusted
     * place was given its longer allowance because leaving would lock it; it is locked now
     * (SPEC.md 11.9). Not an exit: no place is counted as left.
     */
    suspend fun lockUnwatched() {
        val locked = placeExits.unwatched()
        if (locked.isNotEmpty()) {
            Notify.show(context, Notify.PLACES, "unwatched", Texts.placesUnwatched(locked.joinToString { displayName(it.second) }), null)
        }
    }

    /**
     * Geofence exits can come late or not at all (Doze, battery limits). While a place counts
     * as current or a machine's allowance came from one, a fresh fix outside that place counts
     * as leaving it. At most one fix per [minGapMs]; nothing when no place is claimed.
     */
    suspend fun checkPlaceByFix(minGapMs: Long) {
        val now = System.currentTimeMillis()
        if (!placeExits.fixDue(currentPlace.value, now, minGapMs)) return
        val fix = locate() ?: return placeExits.noFix(now)
        outsideByFix(fix)
    }

    /** A fix: the trusted places it is clearly outside count as left (SPEC.md 11.9). */
    @androidx.annotation.VisibleForTesting
    suspend fun outsideByFix(fix: Fix) {
        val left = placeExits.leftByFix(fix, System.currentTimeMillis())
        if (left.isEmpty()) return
        val missed = currentPlace.value in left
        left(left)
        // The geofences missed that exit; registered again, they report the phone's place anew.
        if (missed && fencesOn) monitorPlaces()
    }

    // ---------- network ----------

    private fun watchNetwork() {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                banners.value = banners.value.copy(offline = false)
                if (foreground.value) scope.launch { catchUp() }
                // Back online: what waited for the network goes, unless the relay said to wait.
                if (outbox.pending().isNotEmpty()) scope.launch { flushOutbox() }
            }

            override fun onLost(network: Network) {
                banners.value = banners.value.copy(offline = true)
                onWifi = false
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                onWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
            }
        })
    }

    companion object {
        private const val TAG = "sealctl"
        private const val RATE_LIMITED_UNTIL = "rateLimitedUntil"
        private const val LOCK_MARKS = "lockMarks"
        /** The least time between two fixes for a missed exit: at foreground, and in the background. */
        const val FOREGROUND_FIX_GAP_MS = 60_000L
        const val BACKGROUND_FIX_GAP_MS = 10 * 60_000L

        fun emptyState() = State(emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), null,
            com.sealctl.core.app.Settings(true, true, 0u), emptyList())

        fun emptyLocal() = LocalState(emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList(),
            DeviceInfo("", null, "fcm", false, 0u), 0u, 0u, 0u, 0u, false, false, emptyList(), false, 0u, emptyList(), emptyList())
    }
}

/**
 * A store call: its errors are logged (debug builds) and become null. In debug builds a call on
 * the main thread also shows in logcat as a StrictMode slow call: the store is one connection
 * behind a lock that a sync, prune or report may hold, so the screens read it off the main thread.
 */
inline fun <T> safe(block: () -> T): T? = try {
    if (BuildConfig.DEBUG) android.os.StrictMode.noteSlowCall("sealctl store")
    block()
} catch (e: Exception) {
    dlog("store: ${e.javaClass.simpleName}")
    null
}

/** Debug builds only: release builds make no Log calls (SPEC.md 2 rule 7). Never logs names or values. */
fun dlog(msg: String) {
    if (BuildConfig.DEBUG) Log.w("sealctl", msg)
}

inline fun safeBool(block: () -> Boolean): Boolean = safe(block) ?: false

@Suppress("unused")
private fun JsonObject.longValue(k: String) = this[k]?.jsonPrimitive?.longOrNull
