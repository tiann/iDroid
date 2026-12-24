// SPDX-License-Identifier: GPL-3.0-or-later
import Foundation
import Network
import UserNotifications
import CallKit

struct SimCard: Identifiable, Codable {
    var id: Int { subId }
    let slot: Int
    let subId: Int
    let carrier: String
    let rat: String
    let bars: Int
    let defaultData: Bool
}

struct SmsItem: Identifiable {
    let id = UUID()
    let from: String
    let body: String
    let incoming: Bool
}

struct CallItem: Identifiable {
    let id: String
    let number: String
    let state: String // ringing, dialing, active, holding, disconnected
    let uuid: UUID?
    let isOutgoing: Bool
}

final class BridgeClient: ObservableObject {
    @Published var sims: [SimCard] = []
    @Published var messages: [SmsItem] = []
    @Published var calls: [CallItem] = []
    @Published var connected = false

    var onCallState: ((String, String, String, Bool) -> Void)? // id, number, state, isOutgoing
    private var conn: NWConnection?
    private var buffer = Data()
    private let queue = DispatchQueue(label: "bridge.client", qos: .userInitiated)

    func connect() {
        let c = NWConnection(host: "127.0.0.1", port: 27055, using: .tcp)
        c.stateUpdateHandler = { [weak self] state in
            DispatchQueue.main.async {
                self?.connected = (state == .ready)
            }
            if case .failed = state {
                DispatchQueue.main.asyncAfter(deadline: .now() + 2) { self?.connect() }
            }
        }
        c.start(queue: queue)
        self.conn = c
        receiveLoop(c)
    }

    private func receiveLoop(_ c: NWConnection) {
        c.receive(minimumIncompleteLength: 1, maximumLength: 8192) { [weak self] data, _, isComplete, _ in
            if let data = data { self?.handleChunk(data) }
            if !isComplete { self?.receiveLoop(c) }
        }
    }

    private func handleChunk(_ chunk: Data) {
        buffer.append(chunk)
        while let newline = buffer.firstIndex(of: 0x0A) {
            let line = buffer.subdata(in: 0..<newline)
            buffer.removeSubrange(0...newline)
            handleLine(line)
        }
    }

    private func handleLine(_ data: Data) {
        guard let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              let type = obj["type"] as? String else { return }

        DispatchQueue.main.async {
            switch type {
            case "state":
                if let rawSims = obj["sims"],
                   let simData = try? JSONSerialization.data(withJSONObject: rawSims),
                   let decoded = try? JSONDecoder().decode([SimCard].self, from: simData) {
                    self.sims = decoded
                }
            case "call_state":
                let id = obj["id"] as? String ?? "c1"
                let num = obj["number"] as? String ?? "Unknown"
                let st = obj["state"] as? String ?? "disconnected"
                let isOutgoing = obj["outgoing"] as? Bool ?? false
                self.updateCall(id: id, number: num, state: st, isOutgoing: isOutgoing)
                self.onCallState?(id, num, st, isOutgoing)
            case "sms_rx":
                let from = obj["from"] as? String ?? "Unknown"
                let body = obj["body"] as? String ?? ""
                self.messages.insert(SmsItem(from: from, body: body, incoming: true), at: 0)
                self.postSmsBanner(from: from, body: body)
            case "pong":
                print("[BridgeClient] pong received")
            default:
                break
            }
        }
    }

    private func updateCall(id: String, number: String, state: String, isOutgoing: Bool) {
        if state == "disconnected" {
            calls.removeAll { $0.id == id }
        } else if let idx = calls.firstIndex(where: { $0.id == id }) {
            calls[idx] = CallItem(id: id, number: number, state: state, uuid: calls[idx].uuid, isOutgoing: isOutgoing)
        } else {
            calls.append(CallItem(id: id, number: number, state: state, uuid: nil, isOutgoing: isOutgoing))
        }
    }

    func send(_ dict: [String: Any]) {
        guard let data = try? JSONSerialization.data(withJSONObject: dict) else { return }
        var payload = data
        payload.append(0x0A)
        conn?.send(content: payload, completion: .idempotent)
    }

    func dial(number: String, subId: Int? = nil) {
        var dict: [String: Any] = ["type": "call_dial", "number": number]
        if let subId = subId { dict["subId"] = subId }
        send(dict)
    }

    func sendCallAction(id: String, action: String) {
        send(["type": "call_action", "id": id, "action": action])
    }

    func sendSms(to: String, body: String, subId: Int) {
        messages.insert(SmsItem(from: to, body: body, incoming: false), at: 0)
        send(["type": "sms_tx", "subId": subId, "to": to, "body": body])
    }

    func requestState() {
        send(["type": "get_state"])
    }

    private func postSmsBanner(from: String, body: String) {
        let content = UNMutableNotificationContent()
        content.title = from
        content.body = body
        content.sound = .default
        let req = UNNotificationRequest(identifier: UUID().uuidString, content: content, trigger: nil)
        UNUserNotificationCenter.current().add(req)
    }
}