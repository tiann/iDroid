// SPDX-License-Identifier: GPL-3.0-or-later
import Foundation
import CallKit
import AVFoundation

/// CallKit integration for iDroid cellular calls.
/// Handles both incoming (Android -> iOS) and outgoing (iOS -> Android) cellular calls.
/// WhatsApp VoIP calls use a separate CXProvider configuration and bypass this path.
final class CallKitManager: NSObject, CXProviderDelegate {
    private let provider: CXProvider
    private let bridge: BridgeClient
    private var androidToUuid: [String: UUID] = [:]
    private var uuidToAndroid: [UUID: String] = [:]
    private var callDirections: [UUID: Bool] = [:] // true = outgoing
    private var audioSessionConfigured = false

    init(bridge: BridgeClient) {
        self.bridge = bridge
        let cfg = CXProviderConfiguration()
        cfg.supportsVideo = false
        cfg.maximumCallsPerCallGroup = 1
        cfg.maximumCallGroups = 1
        cfg.supportedHandleTypes = [.phoneNumber]
        cfg.includesCallsInRecents = true
        cfg.ringtoneSound = "ringtone.caf" // Custom ringtone in bundle
        self.provider = CXProvider(configuration: cfg)
        super.init()
        self.provider.setDelegate(self, queue: nil)
        setupAudioSession()
    }

    private func setupAudioSession() {
        let session = AVAudioSession.sharedInstance()
        do {
            try session.setCategory(.playAndRecord, mode: .voiceChat, options: [.allowBluetooth, .allowBluetoothA2DP, .duckOthers])
            try session.setActive(true)
            audioSessionConfigured = true
            print("[CallKitManager] Audio session configured")
        } catch {
            print("[CallKitManager] Audio session setup failed: \(error)")
        }
    }

    // MARK: - Bridge -> CallKit (Android events)

    func handleCallUpdate(androidId: String, number: String, state: String, isOutgoing: Bool = false) {
        switch state {
        case "ringing":
            if isOutgoing {
                // Outgoing call from iOS Phone app: start via CallKit
                startOutgoingCallKit(androidId: androidId, number: number)
            } else {
                // Incoming call from Android: report to CallKit
                reportIncomingCallKit(androidId: androidId, number: number)
            }

        case "dialing":
            // Outgoing call is dialing (progress)
            if let uuid = androidToUuid[androidId] {
                provider.reportOutgoingCall(with: uuid, startedConnectingAt: Date())
            }

        case "active":
            // Call connected
            if let uuid = androidToUuid[androidId] {
                provider.reportOutgoingCall(with: uuid, connectedAt: Date())
            }

        case "holding":
            // Call held - no direct CallKit action needed

        case "disconnected":
            endCallKit(androidId: androidId)

        default:
            break
        }
    }

    private func reportIncomingCallKit(androidId: String, number: String) {
        let uuid = UUID()
        androidToUuid[androidId] = uuid
        uuidToAndroid[uuid] = androidId
        callDirections[uuid] = false

        let update = CXCallUpdate()
        update.remoteHandle = CXHandle(type: .phoneNumber, value: number)
        update.localizedCallerName = number
        update.hasVideo = false

        provider.reportNewIncomingCall(with: uuid, update: update) { [weak self] error in
            if let error = error {
                print("[CallKitManager] Incoming call report failed: \(error)")
                self?.cleanupMappings(for: androidId, uuid: uuid)
            } else {
                print("[CallKitManager] Incoming call reported: \(number)")
            }
        }
    }

    private func startOutgoingCallKit(androidId: String, number: String) {
        let uuid = UUID()
        androidToUuid[androidId] = uuid
        uuidToAndroid[uuid] = androidId
        callDirections[uuid] = true

        let handle = CXHandle(type: .phoneNumber, value: number)
        let action = CXStartCallAction(call: uuid, handle: handle)
        let transaction = CXTransaction(action: action)

        provider.reportCall(with: uuid, updated: CXCallUpdate()) // Initialize
        provider.enqueue(transaction) { [weak self] error in
            if let error = error {
                print("[CallKitManager] Start call failed: \(error)")
                self?.cleanupMappings(for: androidId, uuid: uuid)
            } else {
                print("[CallKitManager] Outgoing call started: \(number)")
            }
        }
    }

    private func endCallKit(androidId: String) {
        guard let uuid = androidToUuid.removeValue(forKey: androidId) else { return }
        uuidToAndroid.removeValue(forKey: uuid)
        callDirections.removeValue(forKey: uuid)

        provider.reportCall(with: uuid, endedAt: Date(), reason: .remoteEnded)
        print("[CallKitManager] Call ended: \(androidId)")
    }

    private func cleanupMappings(for androidId: String, uuid: UUID) {
        androidToUuid.removeValue(forKey: androidId)
        uuidToAndroid.removeValue(forKey: uuid)
        callDirections.removeValue(forKey: uuid)
    }

    // MARK: - CXProviderDelegate (CallKit -> Android)

    func providerDidReset(_ provider: CXProvider) {
        androidToUuid.removeAll()
        uuidToAndroid.removeAll()
        callDirections.removeAll()
        print("[CallKitManager] Provider reset")
    }

    func provider(_ provider: CXProvider, perform action: CXAnswerCallAction) {
        if let id = uuidToAndroid[action.callUUID] {
            print("[CallKitManager] Answering call: \(id)")
            bridge.sendCallAction(id: id, action: "answer")
        }
        action.fulfill()
    }

    func provider(_ provider: CXProvider, perform action: CXEndCallAction) {
        if let id = uuidToAndroid[action.callUUID] {
            print("[CallKitManager] Ending call: \(id)")
            bridge.sendCallAction(id: id, action: "hangup")
        }
        action.fulfill()
    }

    func provider(_ provider: CXProvider, perform action: CXSetMutedCallAction) {
        if let id = uuidToAndroid[action.callUUID] {
            bridge.sendCallAction(id: id, action: action.isMuted ? "mute" : "unmute")
        }
        action.fulfill()
    }

    func provider(_ provider: CXProvider, perform action: CXSetHeldCallAction) {
        if let id = uuidToAndroid[action.callUUID] {
            bridge.sendCallAction(id: id, action: action.isOnHold ? "hold" : "unhold")
        }
        action.fulfill()
    }

    func provider(_ provider: CXProvider, perform action: CXSetAudioRouteCallAction) {
        // Handle audio route changes (speaker/earpiece/bluetooth)
        if let id = uuidToAndroid[action.callUUID] {
            let routeAction = action.route == .speaker ? "speaker_on" : "speaker_off"
            bridge.sendCallAction(id: id, action: routeAction)
        }
        action.fulfill()
    }

    func provider(_ provider: CXProvider, perform action: CXStartCallAction) {
        // Outgoing call initiated from iOS Phone app
        let number = action.handle.value
        print("[CallKitManager] StartCallAction for: \(number)")
        // The bridge will send call_dial to Android; we report connecting
        bridge.dial(number: number)
        // We'll get "dialing" state from Android and report connecting
        action.fulfill()
    }

    // MARK: - WhatsApp VoIP Separation

    /// Create a separate CXProvider for WhatsApp VoIP calls.
    /// This provider does NOT bridge to Android cellular; it uses WhatsApp's own VoIP stack.
    static func createWhatsAppProvider() -> CXProvider {
        let cfg = CXProviderConfiguration()
        cfg.supportsVideo = true
        cfg.maximumCallsPerCallGroup = 1
        cfg.maximumCallGroups = 1
        cfg.supportedHandleTypes = [.phoneNumber, .emailAddress]
        cfg.includesCallsInRecents = true
        cfg.ringtoneSound = "whatsapp_ringtone.caf"
        return CXProvider(configuration: cfg)
    }

    // MARK: - Audio Session Management

    func activateAudioSession() {
        guard !audioSessionConfigured else { return }
        setupAudioSession()
    }

    func deactivateAudioSession() {
        let session = AVAudioSession.sharedInstance()
        do {
            try session.setActive(false, options: .notifyOthersOnDeactivation)
            audioSessionConfigured = false
        } catch {
            print("[CallKitManager] Audio session deactivate failed: \(error)")
        }
    }
}