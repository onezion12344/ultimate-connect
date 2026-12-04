import Foundation

struct AdbResult {
    let status: Int32
    let output: String
    var ok: Bool { status == 0 }
}

enum AdbRunner {
    /// `PHONECLIP_ADB` exists so tests can substitute a recording script.
    static func locate() -> String? {
        let env = ProcessInfo.processInfo.environment["PHONECLIP_ADB"]
        if let env, !env.isEmpty {
            return FileManager.default.isExecutableFile(atPath: env) ? env : nil
        }
        let candidates = [
            "/opt/homebrew/bin/adb",
            "/usr/local/bin/adb",
            NSHomeDirectory() + "/Library/Android/sdk/platform-tools/adb",
        ]
        return candidates.first { FileManager.default.isExecutableFile(atPath: $0) }
    }

    static func run(_ args: [String], stdin: String? = nil,
                    timeout: TimeInterval = 20) -> AdbResult {
        guard let adb = locate() else {
            return AdbResult(status: 127,
                             output: "找不到 adb。安装：brew install android-platform-tools")
        }
        let p = Process()
        p.executableURL = URL(fileURLWithPath: adb)
        p.arguments = args
        let pipe = Pipe()
        p.standardOutput = pipe
        p.standardError = pipe
        let inputPipe: Pipe? = stdin == nil ? nil : Pipe()
        if let inputPipe { p.standardInput = inputPipe }

        do {
            try p.run()
        } catch {
            return AdbResult(status: 127, output: "无法启动 adb：\(error.localizedDescription)")
        }

        // Drain while adb runs: output larger than the pipe buffer would
        // otherwise block the child and look like a timeout.
        let readDone = DispatchSemaphore(value: 0)
        var captured = Data()
        DispatchQueue.global(qos: .userInitiated).async {
            captured = pipe.fileHandleForReading.readDataToEndOfFile()
            readDone.signal()
        }

        if let s = stdin, let inputPipe {
            inputPipe.fileHandleForWriting.write(Data((s + "\n").utf8))
            try? inputPipe.fileHandleForWriting.close()
        }

        var timedOut = false
        let deadline = Date().addingTimeInterval(timeout)
        while p.isRunning && Date() < deadline {
            Thread.sleep(forTimeInterval: 0.05)
        }
        if p.isRunning {
            timedOut = true
            p.terminate()
            let grace = Date().addingTimeInterval(2)
            while p.isRunning && Date() < grace {
                Thread.sleep(forTimeInterval: 0.05)
            }
            if p.isRunning { kill(p.processIdentifier, SIGKILL) }
        }
        p.waitUntilExit()
        _ = readDone.wait(timeout: .now() + 2)

        let text = String(decoding: captured, as: UTF8.self)
            .trimmingCharacters(in: .whitespacesAndNewlines)
        if timedOut {
            return AdbResult(status: 124,
                             output: text.isEmpty ? "adb 超时（\(Int(timeout)) 秒）" : text)
        }
        return AdbResult(status: p.terminationStatus, output: text)
    }

    static func connect(host: String, port: Int) -> AdbResult {
        run(["connect", "\(host):\(port)"])
    }

    /// `adb pair` prompts for the code on stdin; never pass it as an argument.
    static func pair(host: String, port: Int, code: String) -> AdbResult {
        run(["pair", "\(host):\(port)"], stdin: code)
    }

    static func devices() -> AdbResult {
        run(["devices", "-l"])
    }
}
