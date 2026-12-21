package com.net.lldpsniffer.viewmodel

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.annotation.VisibleForTesting
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.net.lldpsniffer.data.ProfileStore
import com.net.lldpsniffer.data.RecordStore
import com.net.lldpsniffer.data.SettingsStore
import com.net.lldpsniffer.model.CapturedPacket
import com.net.lldpsniffer.model.CopyFieldsConfig
import com.net.lldpsniffer.model.CopyFormat
import com.net.lldpsniffer.model.MergedSwitchportRecord
import com.net.lldpsniffer.model.ProtocolType
import com.net.lldpsniffer.model.SwitchProtocolProfile
import com.net.lldpsniffer.model.WebhookConfig
import com.net.lldpsniffer.model.identityChangedBy
import com.net.lldpsniffer.model.isComplete
import com.net.lldpsniffer.model.mergeWithPacket
import com.net.lldpsniffer.model.movedToDifferentPort
import com.net.lldpsniffer.model.toJson
import com.net.lldpsniffer.service.PacketSnifferService
import com.net.lldpsniffer.usb.AdapterInfo
import com.net.lldpsniffer.usb.PeerDevice
import com.net.lldpsniffer.usb.UsbConnectionState
import com.net.lldpsniffer.usb.driver.LinkStatus
import com.net.lldpsniffer.vendor.MacVendorLookup
import com.net.lldpsniffer.webhook.WebhookSendPolicy
import com.net.lldpsniffer.webhook.WebhookSender
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

enum class PacketFilter {
    ALL,
    LLDP,
    CDP
}

@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val recordStore = RecordStore(application)
    private val settingsStore = SettingsStore(application)
    private val profileStore = ProfileStore(application)

    init {
        MacVendorLookup.init(application)
    }

    private val _service = MutableStateFlow<PacketSnifferService?>(null)

    val connectionState: StateFlow<UsbConnectionState> = _service.flatMapLatest { service ->
        service?.connectionState ?: flowOf(UsbConnectionState.Disconnected)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), UsbConnectionState.Disconnected)

    val diagnosticLogs: StateFlow<List<String>> = _service.flatMapLatest { service ->
        service?.diagnosticLogs ?: flowOf(emptyList())
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val linkState: StateFlow<Boolean?> = _service.flatMapLatest { service ->
        service?.linkState ?: flowOf(null)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val linkStatus: StateFlow<LinkStatus?> = _service.flatMapLatest { service ->
        service?.linkStatus ?: flowOf(null)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val adapterInfo: StateFlow<AdapterInfo?> = _service.flatMapLatest { service ->
        service?.adapterInfo ?: flowOf(null)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val peerDevices: StateFlow<List<PeerDevice>> = _service.flatMapLatest { service ->
        service?.peerDevices ?: flowOf(emptyList())
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _packetList = MutableStateFlow<List<CapturedPacket>>(emptyList())
    val packetList: StateFlow<List<CapturedPacket>> = _packetList.asStateFlow()

    private val _selectedFilter = MutableStateFlow(PacketFilter.ALL)
    val selectedFilter: StateFlow<PacketFilter> = _selectedFilter.asStateFlow()

    val filteredPackets: StateFlow<List<CapturedPacket>> = combine(_packetList, _selectedFilter) { list, filter ->
        when (filter) {
            PacketFilter.ALL -> list
            PacketFilter.LLDP -> list.filter { it.protocol == ProtocolType.LLDP }
            PacketFilter.CDP -> list.filter { it.protocol == ProtocolType.CDP }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _selectedPacket = MutableStateFlow<CapturedPacket?>(null)
    val selectedPacket: StateFlow<CapturedPacket?> = _selectedPacket.asStateFlow()

    private val _historyLimit = MutableStateFlow(settingsStore.loadHistoryLimit())
    val historyLimit: StateFlow<Int> = _historyLimit.asStateFlow()

    private val _history = MutableStateFlow(applyHistoryLimit(recordStore.load(), _historyLimit.value))
    val history: StateFlow<List<MergedSwitchportRecord>> = _history.asStateFlow()

    private val _currentRecord = MutableStateFlow<MergedSwitchportRecord?>(null)
    val currentRecord: StateFlow<MergedSwitchportRecord?> = _currentRecord.asStateFlow()

    private val _currentRecordFinalized = MutableStateFlow(false)
    val currentRecordFinalized: StateFlow<Boolean> = _currentRecordFinalized.asStateFlow()

    private val _copyFieldsConfig = MutableStateFlow(settingsStore.loadCopyFieldsConfig())
    val copyFieldsConfig: StateFlow<CopyFieldsConfig> = _copyFieldsConfig.asStateFlow()

    private val _copyFormat = MutableStateFlow(settingsStore.loadCopyFormat())
    val copyFormat: StateFlow<CopyFormat> = _copyFormat.asStateFlow()

    private val _webhookConfig = MutableStateFlow(settingsStore.loadWebhookConfig())
    val webhookConfig: StateFlow<WebhookConfig> = _webhookConfig.asStateFlow()

    private val _showLogViews = MutableStateFlow(settingsStore.loadShowLogViews())
    val showLogViews: StateFlow<Boolean> = _showLogViews.asStateFlow()

    private val _smartFinalizationEnabled = MutableStateFlow(settingsStore.loadSmartFinalizationEnabled())
    val smartFinalizationEnabled: StateFlow<Boolean> = _smartFinalizationEnabled.asStateFlow()

    private val _switchMemoryLimit = MutableStateFlow(settingsStore.loadSwitchMemoryLimit())
    val switchMemoryLimit: StateFlow<Int> = _switchMemoryLimit.asStateFlow()

    private val _switchProfiles = MutableStateFlow<List<SwitchProtocolProfile>>(profileStore.load())
    val switchProfiles: StateFlow<List<SwitchProtocolProfile>> = _switchProfiles.asStateFlow()

    private val _soloHostPeer = MutableStateFlow<PeerDevice?>(null)
    val soloHostPeer: StateFlow<PeerDevice?> = _soloHostPeer.asStateFlow()

    private var currentSessionId: String? = null
    private var sessionFinalizedThisSession = false
    private var linkDownDebounceJob: Job? = null
    private var pendingLinkFlapCheck = false
    private var soloHostCheckJob: Job? = null
    private var sessionTimeoutJob: Job? = null
    private var webhookPolicy: WebhookSendPolicy? = null
    private var webhookDeadlineJob: Job? = null

    /** Test seam: when set, captures webhook sends instead of performing HTTP. */
    @VisibleForTesting
    internal var testWebhookSink: ((MergedSwitchportRecord) -> Unit)? = null

    private var packetCollectionJob: Job? = null
    private var linkStateCollectionJob: Job? = null
    private var connectionStateCollectionJob: Job? = null

    fun bindService(service: PacketSnifferService) {
        _service.value = service
        // Cancel any collector from a prior bind (e.g. service reconnect after a crash) so
        // we never end up with two concurrent collectors double-inserting every packet.
        packetCollectionJob?.cancel()
        packetCollectionJob = viewModelScope.launch {
            service.capturedPackets.collect { packet ->
                // An uncaught exception here would cancel this coroutine per Flow semantics,
                // permanently killing packet display for the rest of the session while the
                // service's independent diagnostic log kept confirming reception - silently
                // swallowing one bad packet is safer than losing the whole collector.
                try {
                    _packetList.update { current ->
                        (listOf(packet) + current).take(200) // Keep latest 200 packets
                    }
                    onPacketForRecord(packet)
                } catch (e: Exception) {
                    android.util.Log.e("MainViewModel", "Error handling captured packet", e)
                }
            }
        }

        linkStateCollectionJob?.cancel()
        linkStateCollectionJob = viewModelScope.launch {
            service.linkState.collect { onLinkStateChanged(it) }
        }

        connectionStateCollectionJob?.cancel()
        connectionStateCollectionJob = viewModelScope.launch {
            service.connectionState.collect { state ->
                if (state is UsbConnectionState.Disconnected) onDeviceFullyDisconnected()
            }
        }
    }

    fun unbindService() {
        packetCollectionJob?.cancel()
        packetCollectionJob = null
        linkStateCollectionJob?.cancel()
        linkStateCollectionJob = null
        connectionStateCollectionJob?.cancel()
        connectionStateCollectionJob = null
        _service.value = null
    }

    @VisibleForTesting
    internal fun onLinkStateChanged(linkUp: Boolean?) {
        if (linkUp == true) {
            if (linkDownDebounceJob != null) {
                pendingLinkFlapCheck = true
            }
            linkDownDebounceJob?.cancel()
            linkDownDebounceJob = null
            if (currentSessionId == null) {
                startNewSession()
            }
        } else {
            if (currentSessionId != null && linkDownDebounceJob == null) {
                linkDownDebounceJob = viewModelScope.launch {
                    delay(5000)
                    finalizeSession()
                }
            }
        }
    }

    private fun startNewSession() {
        currentSessionId = UUID.randomUUID().toString()
        sessionFinalizedThisSession = false
        pendingLinkFlapCheck = false
        webhookPolicy = WebhookSendPolicy()
        // Deadline: if neither protocol pair completes the record within 60s of the
        // session starting (single-protocol switch left plugged in), post what we have
        // so the webhook doesn't wait indefinitely for a link-down that may not come.
        webhookDeadlineJob?.cancel()
        webhookDeadlineJob = viewModelScope.launch {
            delay(60_000)
            maybeSendSessionWebhook(allowBaseSend = true)
        }
        _currentRecord.value = null
        _currentRecordFinalized.value = false
        _soloHostPeer.value = null
        soloHostCheckJob?.cancel()
        // If a full minute passes with no LLDP/CDP frame but exactly one other host is
        // seen on the link, this is very likely a direct connection to an end device
        // (laptop, phone) rather than a switch, which would normally emit frames within
        // 30-60s - so show "connected to a host" instead of an indefinite spinner.
        soloHostCheckJob = viewModelScope.launch {
            delay(60_000)
            if (_currentRecord.value == null) {
                peerDevices.value.singleOrNull()?.let { _soloHostPeer.value = it }
            }
        }
    }

    @VisibleForTesting
    internal fun onPacketForRecord(packet: CapturedPacket) {
        var sessionId = currentSessionId ?: return
        if (packet.lldpFrame == null && packet.cdpFrame == null) return

        var base = _currentRecord.value
        if (pendingLinkFlapCheck) {
            pendingLinkFlapCheck = false
            if (base != null && base.movedToDifferentPort(packet)) {
                _service.value?.usbConnectionManager?.logDiag(
                    "Cable moved after brief link flap (from port=${base.portId} to ${packet.lldpFrame?.portId ?: packet.cdpFrame?.portId}) - starting new session."
                )
                finalizeSession()
                startNewSession()
                sessionId = currentSessionId ?: return
                base = null
            }
        }

        val isNewRecord = base == null
        if (base == null) base = MergedSwitchportRecord(id = sessionId, startTime = System.currentTimeMillis())

        if (isNewRecord) {
            // Some switches only ever advertise one of LLDP/CDP, so a dual-protocol signal
            // would never fire - without this timeout, such a session would sit open until
            // link-down/disconnect. 40s comfortably covers the typical ~30s LLDP interval
            // while being fast enough for interactive use.
            //
            // Smart finalization: if we've seen this switch before and it only sends one
            // protocol, use a shorter 3s grace period instead of 40s.
            val timeoutMs = if (_smartFinalizationEnabled.value) {
                getSmartFinalizationTimeout(packet)
            } else {
                40_000L
            }

            sessionTimeoutJob?.cancel()
            sessionTimeoutJob = viewModelScope.launch {
                delay(timeoutMs)
                finalizeCurrentRecordIfPending()
            }
        }

        _service.value?.usbConnectionManager?.logDiag(
            "BEFORE merge: base.hasLldp=${base.hasLldp}, base.hasCdp=${base.hasCdp}, " +
                "packet.lldp=${packet.lldpFrame != null}, packet.cdp=${packet.cdpFrame != null}"
        )

        val merged = base.mergeWithPacket(packet)
        _currentRecord.value = merged
        soloHostCheckJob?.cancel()
        _soloHostPeer.value = null

        // Dumps the post-merge record so a bad field can be traced from the exported log
        // alone - the USB-C port is occupied by the adapter during capture, so live adb
        // inspection of app state isn't an option while a session is running.
        _service.value?.usbConnectionManager?.logDiag(
            "AFTER merge: switchName=${merged.switchName}, portId=${merged.portId}, " +
                "chassisId=${merged.chassisId}, vlanId=${merged.vlanId}, managementIp=${merged.managementIp}, " +
                "duplex=${merged.duplex}, platform=${merged.platform}, softwareVersion=${merged.softwareVersion}, " +
                "capabilities=${merged.capabilities}, portDescription=${merged.portDescription}, " +
                "hasLldp=${merged.hasLldp}, hasCdp=${merged.hasCdp}, finalized=$sessionFinalizedThisSession"
        )

        // Once both LLDP and CDP have each contributed a frame, that's a definitive "nothing
        // more is coming from the other protocol" signal - finalize (and fire the webhook)
        // right away instead of waiting for the timeout. For switches that only send one
        // protocol type, the timeout above handles finalization.
        //
        // IMPORTANT: If a smart finalization 3s timeout already fired (finalizing CDP-only),
        // but then LLDP arrives, we need to re-finalize with the complete merged data.
        if (merged.hasLldp && merged.hasCdp) {
            sessionTimeoutJob?.cancel()
            sessionTimeoutJob = null
            if (!sessionFinalizedThisSession) {
                finalizeCurrentRecordIfPending()
            } else {
                // Session was already finalized (likely by premature smart timeout), but now
                // we have both protocols - update history with the complete merged record.
                // Only re-push when the record actually gained something (a protocol it didn't
                // have at finalize time or a VLAN change); repeat packets must not spam
                // history saves.
                pushToHistory(merged)
                updateSwitchProfile(merged)
            }
        }

        // Webhook: the policy sends the base webhook once both protocols are in (and via the
        // 60s deadline / session-end paths elsewhere), and resends only on a VLAN change.
        // Calling it on every packet is safe — repeat packets are no-ops by design.
        maybeSendSessionWebhook(allowBaseSend = merged.hasLldp && merged.hasCdp)
    }

    /**
     * Returns the timeout in milliseconds for session finalization. If smart finalization is
     * enabled and we recognize this switch as single-protocol, returns 3s; otherwise 40s.
     */
    private fun getSmartFinalizationTimeout(packet: CapturedPacket): Long {
        val switchId = packet.lldpFrame?.chassisId ?: packet.cdpFrame?.deviceId ?: return 40_000L
        val softwareVersion = packet.cdpFrame?.softwareVersion
            ?: packet.lldpFrame?.systemDescription

        val profile = _switchProfiles.value.firstOrNull { it.switchId == switchId } ?: return 40_000L

        // If version changed, treat as unknown switch
        if (profile.softwareVersion != null && profile.softwareVersion != softwareVersion) {
            return 40_000L
        }

        // If this switch historically sends both protocols, wait full timeout
        if (profile.observedProtocols.size > 1) {
            return 40_000L
        }

        // Known single-protocol switch - use 3s grace period
        return 3_000L
    }

    /** Pushes the current record to history/webhook if this session hasn't already finalized. */
    private fun finalizeCurrentRecordIfPending() {
        val record = _currentRecord.value ?: return
        if (sessionFinalizedThisSession) return
        pushToHistory(record)
        updateSwitchProfile(record)
        sessionFinalizedThisSession = true
        _currentRecordFinalized.value = true
        sessionTimeoutJob?.cancel()
        sessionTimeoutJob = null
    }

    /**
     * Updates or creates a switch protocol profile based on the finalized session.
     * Only runs when smart finalization is enabled.
     */
    private fun updateSwitchProfile(record: MergedSwitchportRecord) {
        if (!_smartFinalizationEnabled.value) return

        val switchId = record.chassisId ?: return
        val softwareVersion = record.softwareVersion ?: record.systemDescription
        val observedProtocols = mutableSetOf<ProtocolType>()
        if (record.hasLldp) observedProtocols.add(ProtocolType.LLDP)
        if (record.hasCdp) observedProtocols.add(ProtocolType.CDP)

        if (observedProtocols.isEmpty()) return

        val profiles = _switchProfiles.value.toMutableList()
        val existingIndex = profiles.indexOfFirst { it.switchId == switchId }

        val updatedProfile = if (existingIndex >= 0) {
            val existing = profiles[existingIndex]
            // If version changed, reset the profile
            if (existing.softwareVersion != null && existing.softwareVersion != softwareVersion) {
                SwitchProtocolProfile(
                    switchId = switchId,
                    softwareVersion = softwareVersion,
                    observedProtocols = observedProtocols,
                    lastSeen = System.currentTimeMillis(),
                    sessionCount = 1
                )
            } else {
                // Merge protocols seen across sessions
                existing.copy(
                    softwareVersion = softwareVersion ?: existing.softwareVersion,
                    observedProtocols = existing.observedProtocols + observedProtocols,
                    lastSeen = System.currentTimeMillis(),
                    sessionCount = existing.sessionCount + 1
                )
            }
        } else {
            SwitchProtocolProfile(
                switchId = switchId,
                softwareVersion = softwareVersion,
                observedProtocols = observedProtocols,
                lastSeen = System.currentTimeMillis(),
                sessionCount = 1
            )
        }

        if (existingIndex >= 0) {
            profiles[existingIndex] = updatedProfile
        } else {
            profiles.add(updatedProfile)
        }

        // Save to disk (enforces memory limit) and reload to sync in-memory state
        profileStore.save(profiles, _switchMemoryLimit.value)
        _switchProfiles.value = profileStore.load()
    }

    private fun pushToHistory(record: MergedSwitchportRecord) {
        val finalized = record.copy(endTime = record.endTime ?: System.currentTimeMillis())
        _history.update { current ->
            val withoutDuplicate = current.filterNot { it.id == record.id }
            applyHistoryLimit(listOf(finalized) + withoutDuplicate, _historyLimit.value)
        }
        recordStore.save(_history.value)
    }

    private fun applyHistoryLimit(records: List<MergedSwitchportRecord>, limit: Int): List<MergedSwitchportRecord> =
        if (limit == SettingsStore.HISTORY_LIMIT_UNLIMITED) records else records.take(limit)

    fun setHistoryLimit(limit: Int) {
        _historyLimit.value = limit
        settingsStore.saveHistoryLimit(limit)
        _history.update { applyHistoryLimit(it, limit) }
        recordStore.save(_history.value)
    }

    /**
     * Single entry point for session webhooks. Asks the per-session policy whether this
     * record warrants a post (base send once both protocols are seen, VLAN-change resend)
     * and sends it if so. The 60s deadline and session-end paths call this too - the policy
     * decides, so callers never need to track "already sent" state themselves.
     */
    private fun maybeSendSessionWebhook(allowBaseSend: Boolean) {
        val record = _currentRecord.value ?: return
        if (record.packetCount == 0) return
        val policy = webhookPolicy ?: return
        val finalized = record.copy(endTime = record.endTime ?: System.currentTimeMillis())
        if (!policy.shouldSend(finalized, allowBaseSend)) return
        if (allowBaseSend) {
            webhookDeadlineJob?.cancel()
            webhookDeadlineJob = null
        }
        sendSessionWebhook(finalized)
    }

    private fun sendSessionWebhook(record: MergedSwitchportRecord) {
        testWebhookSink?.let { sink ->
            sink(record)
            return
        }
        val config = _webhookConfig.value
        if (!config.enabled || config.url.isBlank()) return
        viewModelScope.launch {
            val result = WebhookSender.send(config, record, _copyFieldsConfig.value)
            val logSink = _service.value?.usbConnectionManager
            if (result.success) {
                logSink?.logDiag("Webhook sent successfully (HTTP ${result.httpCode})")
            } else {
                logSink?.logDiag("Webhook send failed: ${result.errorMessage}")
            }
        }
    }

    /**
     * A full USB detach is an unambiguous end of the session - unlike a live link-down (which
     * could just be a brief renegotiation and is given a 5s debounce, see [onLinkStateChanged]),
     * there is no "it might come back" case here. Finalizing (and sending the webhook for)
     * whatever was captured immediately, rather than waiting on that debounce, avoids losing
     * the session and its webhook if the app is closed before the debounce fires.
     */
    private fun onDeviceFullyDisconnected() {
        linkDownDebounceJob?.cancel()
        linkDownDebounceJob = null
        if (currentSessionId != null) {
            finalizeSession()
        }
    }

    private fun finalizeSession() {
        val record = _currentRecord.value
        if (record != null && !sessionFinalizedThisSession && record.packetCount > 0) {
            pushToHistory(record)
        }
        // Session end is the last-chance webhook trigger: if neither the both-protocols
        // fast path nor the 60s deadline posted yet, the policy sends now.
        maybeSendSessionWebhook(allowBaseSend = true)
        currentSessionId = null
        sessionFinalizedThisSession = false
        pendingLinkFlapCheck = false
        linkDownDebounceJob = null
        soloHostCheckJob?.cancel()
        soloHostCheckJob = null
        sessionTimeoutJob?.cancel()
        sessionTimeoutJob = null
        webhookPolicy = null
        webhookDeadlineJob?.cancel()
        webhookDeadlineJob = null
        _currentRecord.value = null
        _currentRecordFinalized.value = false
        _soloHostPeer.value = null
    }

    fun endCurrentRecordManually() {
        finalizeCurrentRecordIfPending()
    }

    fun renameRecord(id: String, newName: String) {
        _currentRecord.value?.let { current ->
            if (current.id == id) {
                _currentRecord.value = current.copy(name = newName)
            }
        }
        var changed = false
        _history.update { current ->
            current.map {
                if (it.id == id) {
                    changed = true
                    it.copy(name = newName)
                } else it
            }
        }
        if (changed) recordStore.save(_history.value)
    }

    fun deleteHistoryRecord(id: String) {
        _history.update { current -> current.filterNot { it.id == id } }
        recordStore.save(_history.value)
    }

    fun clearAllHistory() {
        _history.value = emptyList()
        recordStore.save(emptyList())
    }

    fun updateCopyFieldsConfig(config: CopyFieldsConfig) {
        _copyFieldsConfig.value = config
        settingsStore.saveCopyFieldsConfig(config)
    }

    fun setCopyFormat(format: CopyFormat) {
        _copyFormat.value = format
        settingsStore.saveCopyFormat(format)
    }

    fun updateWebhookConfig(config: WebhookConfig) {
        _webhookConfig.value = config
        settingsStore.saveWebhookConfig(config)
    }

    fun sendTestWebhook(onResult: (WebhookSender.Result) -> Unit) {
        val sample = MergedSwitchportRecord(
            id = "test",
            name = "Test Webhook Record",
            startTime = System.currentTimeMillis(),
            endTime = System.currentTimeMillis(),
            switchName = "test-switch.example.com",
            portId = "GigabitEthernet1/0/1",
            chassisId = "Example-Switch-Model",
            vlanId = 10,
            managementIp = "192.0.2.1",
            duplex = "Full",
            portDescription = "Test Interface Description",
            systemDescription = "Example system description string",
            platform = "Example Platform",
            softwareVersion = "1.0.0",
            capabilities = "Switch, Router",
            ttlSeconds = 120,
            packetCount = 1,
            hasLldp = true,
            hasCdp = true
        )
        viewModelScope.launch {
            val result = WebhookSender.send(_webhookConfig.value, sample, _copyFieldsConfig.value)
            onResult(result)
        }
    }

    fun setShowLogViews(show: Boolean) {
        _showLogViews.value = show
        settingsStore.saveShowLogViews(show)
    }

    fun setSmartFinalizationEnabled(enabled: Boolean) {
        _smartFinalizationEnabled.value = enabled
        settingsStore.saveSmartFinalizationEnabled(enabled)
    }

    fun setSwitchMemoryLimit(limit: Int) {
        _switchMemoryLimit.value = limit
        settingsStore.saveSwitchMemoryLimit(limit)
        // Re-save profiles with new limit to enforce it immediately
        profileStore.save(_switchProfiles.value, limit)
        _switchProfiles.value = profileStore.load()
    }

    fun clearSwitchProfiles() {
        _switchProfiles.value = emptyList()
        profileStore.clear()
    }

    fun deleteSwitchProfile(switchId: String) {
        val updated = _switchProfiles.value.filterNot { it.switchId == switchId }
        _switchProfiles.value = updated
        profileStore.save(updated, _switchMemoryLimit.value)
    }

    fun setFilter(filter: PacketFilter) {
        _selectedFilter.value = filter
    }

    fun selectPacket(packet: CapturedPacket?) {
        _selectedPacket.value = packet
    }

    fun clearPackets() {
        _packetList.value = emptyList()
        _selectedPacket.value = null
    }

    fun exportHardwareLogs(context: Context): Uri? {
        val file = _service.value?.usbConnectionManager?.exportLogsToFile()
            ?: run {
                val fallbackFile = File(context.cacheDir, "l2_hardware_logs.txt")
                if (fallbackFile.exists()) fallbackFile else null
            }
        if (file == null || !file.exists()) return null
        return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }

    fun clearHardwareLogs() {
        _service.value?.usbConnectionManager?.clearDiagLogs()
    }

    val availableDriverNames: List<String>
        get() = _service.value?.usbConnectionManager?.availableDriverNames ?: emptyList()

    fun setDriverOverride(vendorId: Int, productId: Int, driverName: String?) {
        _service.value?.usbConnectionManager?.setDriverOverrideAndReconnect(vendorId, productId, driverName)
    }

    fun exportPacketsToJson(context: Context): Uri? {
        val packets = _packetList.value
        if (packets.isEmpty()) return null

        val dateFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
        val fileName = "l2_packets_${dateFormat.format(Date())}.json"
        val file = File(context.cacheDir, fileName)

        val jsonBuilder = StringBuilder()
        jsonBuilder.append("[\n")
        packets.forEachIndexed { index, pkt ->
            jsonBuilder.append("  {\n")
            jsonBuilder.append("    \"id\": \"${pkt.id}\",\n")
            jsonBuilder.append("    \"timestamp\": ${pkt.timestamp},\n")
            jsonBuilder.append("    \"protocol\": \"${pkt.protocol}\",\n")
            jsonBuilder.append("    \"srcMac\": \"${pkt.srcMac}\",\n")
            jsonBuilder.append("    \"dstMac\": \"${pkt.dstMac}\",\n")
            jsonBuilder.append("    \"length\": ${pkt.length}\n")
            jsonBuilder.append("  }${if (index < packets.size - 1) "," else ""}\n")
        }
        jsonBuilder.append("]\n")

        file.writeText(jsonBuilder.toString())
        return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }

    fun exportRecordToJson(context: Context, record: MergedSwitchportRecord): Uri? {
        val dateFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
        val fileName = "l2_record_${dateFormat.format(Date())}.json"
        val file = File(context.cacheDir, fileName)
        file.writeText(record.toJson().toString(2))
        return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }

    fun exportHistoryToJson(context: Context): Uri? {
        val records = _history.value
        if (records.isEmpty()) return null
        val dateFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
        val fileName = "l2_history_${dateFormat.format(Date())}.json"
        val file = File(context.cacheDir, fileName)
        val array = JSONArray()
        records.forEach { array.put(it.toJson()) }
        file.writeText(array.toString(2))
        return FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    }

    override fun onCleared() {
        finalizeSession()
        super.onCleared()
    }
}
