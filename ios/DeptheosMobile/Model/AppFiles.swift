import CoreTransferable
import Foundation
import UniformTypeIdentifiers

/// The app's own folders: the history in Application Support, captures
/// and imports in Documents (On My iPhone › Deptheos), with new names that
/// never replace a file.
enum AppFiles {
    static func historyDirectory() throws -> URL {
        let support = try FileManager.default.url(
            for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil,
            create: true)
        let directory = support.appending(path: "Deptheos/History", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        return directory
    }

    /// Holds Documents and the history. The engine names a frame in it from
    /// the container, so a container moved on reinstall moves nothing.
    static func containerDirectory() throws -> URL {
        let documents = try FileManager.default.url(
            for: .documentDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
        return documents.deletingLastPathComponent().standardizedFileURL
    }

    /// Named for the time it is made.
    static func newFolder(in parent: String, named prefix: String) throws -> URL {
        let name = timedName(prefix)
        let root = try ownedDirectory(parent)
        let folder = firstFree { n in
            root.appending(path: n.map { "\(name) \($0)" } ?? name, directoryHint: .isDirectory)
        }
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        return folder
    }

    /// `prefix` and the time.
    private nonisolated static func timedName(_ prefix: String) -> String {
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.dateFormat = "'\(prefix)' yyyy-MM-dd HH.mm.ss"
        return formatter.string(from: .now)
    }

    /// A new copy in Imports, made whole before it is used: written into
    /// its `part` in Importing, then renamed into Imports
    /// (`ImportCopy.commit`), so a copy stopped or cut short never leaves
    /// half a folder there. `named` for a folder's copy, which names its
    /// stack as the original would; else "Import" and the time.
    nonisolated static func newImport(named name: String? = nil) throws -> ImportCopy {
        let name = name ?? timedName("Import")
        let (root, staging) = (try ownedDirectory("Imports"), try importingDirectory())
        var n: Int?
        while true {
            let candidate = n.map { "\(name) \($0)" } ?? name
            let folder = root.appending(path: candidate, directoryHint: .isDirectory)
            let part = staging.appending(path: candidate, directoryHint: .isDirectory)
            if !FileManager.default.fileExists(atPath: folder.path),
               !FileManager.default.fileExists(atPath: part.path)
            {
                try FileManager.default.createDirectory(at: part, withIntermediateDirectories: false)
                // Kept by the rename.
                notBackedUp(part)
                return ImportCopy(folder: folder, part: part)
            }
            n = (n ?? 1) + 1
        }
    }

    /// Copies an earlier launch left unfinished. Only Importing: a folder
    /// in Imports is whole whatever its name. Nothing copies at launch.
    nonisolated static func sweepImporting() {
        guard let staging = try? importingDirectory(),
              let names = try? FileManager.default.contentsOfDirectory(atPath: staging.path)
        else { return }
        for name in names {
            try? FileManager.default.removeItem(at: staging.appending(path: name))
        }
    }

    /// Copies on their way into Imports, on its volume but out of sight in
    /// Files.
    private nonisolated static func importingDirectory() throws -> URL {
        let support = try FileManager.default.url(
            for: .applicationSupportDirectory, in: .userDomainMask, appropriateFor: nil,
            create: true)
        let directory = support.appending(path: "Deptheos/Importing", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        return directory
    }

    /// Made if missing.
    nonisolated static func importsFolder() throws -> URL {
        try ownedDirectory("Imports")
    }

    /// Where the copies from Photos and Files go, made or not.
    nonisolated static func importsPath() -> String {
        let documents = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
        return documents.appending(path: "Imports", directoryHint: .isDirectory).path
    }

    /// Left out of backups: a copy of frames in Photos or Files too. A
    /// camera burst is the only copy, and is backed up.
    nonisolated static func notBackedUp(_ folder: URL) {
        var folder = folder
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? folder.setResourceValues(values)
    }

    /// The Library is backed up but for Recently Deleted (ADR-170). Called
    /// once the engine has opened it, so its format has passed; the folder
    /// stays, so what a delete moves in later is left out too.
    nonisolated static func leaveRecentlyDeletedOutOfBackup(_ library: URL) {
        let deleted = library.appending(path: "Deleted", directoryHint: .isDirectory)
        try? FileManager.default.createDirectory(at: deleted, withIntermediateDirectories: true)
        notBackedUp(deleted)
    }

    /// As the system counts it for what the user asked for.
    nonisolated static func freeSpace() -> Int64? {
        let documents = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
        return try? documents.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey])
            .volumeAvailableCapacityForImportantUsage
    }

    /// `prefix-<uuid>`, for a file handed to or copied out of another app.
    nonisolated static func newTemporaryFolder(prefix: String) throws -> URL {
        let folder = FileManager.default.temporaryDirectory
            .appending(path: "\(prefix)-\(UUID().uuidString)", directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        return folder
    }

    /// Delete an earlier launch's temporary folders: exports handed off and
    /// renders dragged out (nothing says when they're done), diagnostics,
    /// and photos copied out of Photos. Nothing uses them at launch.
    nonisolated static func sweepTemporaryFolders() {
        let fileManager = FileManager.default
        let temporary = fileManager.temporaryDirectory
        guard let names = try? fileManager.contentsOfDirectory(atPath: temporary.path) else { return }
        let prefixes = ["Export-", "Drag-", "Photo-", "Diagnostics-"]
        for name in names where prefixes.contains(where: name.hasPrefix) {
            try? fileManager.removeItem(at: temporary.appending(path: name))
        }
    }

    /// Numbered when taken (two cameras' DSC_0001.JPG).
    nonisolated static func unusedName(_ name: String, in folder: URL) -> URL {
        let (stem, ext) = ((name as NSString).deletingPathExtension, (name as NSString).pathExtension)
        return firstFree { n in
            guard let n else { return folder.appending(path: name) }
            return folder.appending(path: ext.isEmpty ? "\(stem) \(n)" : "\(stem) \(n).\(ext)")
        }
    }

    /// The first of `candidate(nil)`, `candidate(2)`, … nothing is at.
    private nonisolated static func firstFree(_ candidate: (Int?) -> URL) -> URL {
        var url = candidate(nil)
        var n = 2
        while FileManager.default.fileExists(atPath: url.path) {
            url = candidate(n)
            n += 1
        }
        return url
    }

    private nonisolated static func ownedDirectory(_ name: String) throws -> URL {
        let documents = try FileManager.default.url(
            for: .documentDirectory, in: .userDomainMask, appropriateFor: nil, create: true)
        let directory = documents.appending(path: name, directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        return directory
    }
}

/// A copy on its way into Imports: `part` until committed as `folder`.
nonisolated struct ImportCopy: Sendable {
    let folder: URL
    let part: URL

    /// The copy is whole: renamed into place. `false` when it couldn't be.
    func commit() -> Bool {
        (try? FileManager.default.moveItem(at: part, to: folder)) != nil
    }

    /// Stopped or empty: what was copied goes.
    func discard() {
        try? FileManager.default.removeItem(at: part)
    }

    /// Committed if `keep` and it can be, else discarded; whether it was
    /// committed.
    func commitOrDiscard(_ keep: Bool) -> Bool {
        if keep && commit() { return true }
        discard()
        return false
    }

    /// The path the copy is added at, once committed.
    var path: String { folder.standardizedFileURL.path }
}

/// A photo from the Photos library, as its original file.
struct PhotoFile: Transferable {
    let url: URL

    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(importedContentType: .image) { received in
            // The received file lives only for this call: copy it out.
            let copy = try AppFiles.newTemporaryFolder(prefix: "Photo")
            let target = copy.appending(path: received.file.lastPathComponent)
            try FileManager.default.copyItem(at: received.file, to: target)
            return PhotoFile(url: target)
        }
    }
}
