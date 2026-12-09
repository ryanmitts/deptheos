// Drives one Deptheos instance by PID for web/scripts/shots/desktop.sh.
// Every event first checks that this PID is the frontmost app, or exits 3.
//   drive window <pid>                  window id, x, y, w, h (points)
//   drive front <pid>                   exit 0 if frontmost
//   drive activate <pid>
//   drive key <pid> <keycode> [cmd,shift,alt,ctrl]
//   drive type <pid> <text>
//   drive move|click|dclick <pid> <x> <y> [mods]   window points
//   drive drag <pid> <x1> <y1> <x2> <y2> [alt]
//   drive scroll <pid> <x> <y> <dy>
import AppKit
import CoreGraphics

func fail(_ s: String, _ code: Int32 = 2) -> Never {
  FileHandle.standardError.write((s + "\n").data(using: .utf8)!); exit(code)
}
let a = CommandLine.arguments
guard a.count >= 3, let pid = pid_t(a[2]) else { fail("usage: drive <cmd> <pid> ...") }

func mainWindow() -> (id: Int, r: CGRect)? {
  let list = CGWindowListCopyWindowInfo([.optionOnScreenOnly, .excludeDesktopElements], kCGNullWindowID) as? [[String: Any]] ?? []
  var best: (Int, CGRect)? = nil
  for w in list where (w[kCGWindowOwnerPID as String] as? pid_t) == pid && (w[kCGWindowLayer as String] as? Int) == 0 {
    guard let b = w[kCGWindowBounds as String] as? [String: CGFloat] else { continue }
    let r = CGRect(x: b["X"]!, y: b["Y"]!, width: b["Width"]!, height: b["Height"]!)
    if r.width * r.height > (best?.1.width ?? 0) * (best?.1.height ?? 0) { best = (w[kCGWindowNumber as String] as! Int, r) }
  }
  return best
}
func checkFront() {
  guard NSWorkspace.shared.frontmostApplication?.processIdentifier == pid else { fail("pid \(pid) is not frontmost", 3) }
}
func global(_ x: String, _ y: String) -> CGPoint {
  guard let w = mainWindow() else { fail("no window") }
  return CGPoint(x: w.r.minX + CGFloat(Double(x)!), y: w.r.minY + CGFloat(Double(y)!))
}
func mouse(_ t: CGEventType, _ p: CGPoint, _ flags: CGEventFlags = [], clicks: Int64 = 1) {
  let e = CGEvent(mouseEventSource: nil, mouseType: t, mouseCursorPosition: p, mouseButton: .left)!
  e.flags = flags
  e.setIntegerValueField(.mouseEventClickState, value: clicks)
  e.post(tap: .cghidEventTap)
  usleep(20_000)
}
func flags(_ s: String?) -> CGEventFlags {
  var f: CGEventFlags = []
  for m in (s ?? "").split(separator: ",") {
    switch m { case "cmd": f.insert(.maskCommand); case "shift": f.insert(.maskShift)
    case "alt": f.insert(.maskAlternate); case "ctrl": f.insert(.maskControl); default: fail("modifier \(m)") }
  }
  return f
}

switch a[1] {
case "window":
  guard let w = mainWindow() else { fail("no window", 1) }
  print(w.id, Int(w.r.minX), Int(w.r.minY), Int(w.r.width), Int(w.r.height))
case "front":
  exit(NSWorkspace.shared.frontmostApplication?.processIdentifier == pid ? 0 : 1)
case "activate":
  guard let app = NSRunningApplication(processIdentifier: pid) else { fail("no app") }
  app.activate()
  usleep(400_000)
case "key":
  checkFront()
  let code = CGKeyCode(a[3])!, f = flags(a.count > 4 ? a[4] : nil)
  for down in [true, false] {
    let e = CGEvent(keyboardEventSource: nil, virtualKey: code, keyDown: down)!
    e.flags = f
    e.postToPid(pid)
    usleep(40_000)
  }
case "type":
  checkFront()
  for ch in a[3].utf16 {
    for down in [true, false] {
      let e = CGEvent(keyboardEventSource: nil, virtualKey: 0, keyDown: down)!
      var c = ch
      e.keyboardSetUnicodeString(stringLength: 1, unicodeString: &c)
      e.postToPid(pid)
      usleep(20_000)
    }
  }
case "move":
  checkFront(); mouse(.mouseMoved, global(a[3], a[4]))
case "click", "dclick":
  checkFront()
  let p = global(a[3], a[4]), f = flags(a.count > 5 ? a[5] : nil)
  mouse(.mouseMoved, p); usleep(100_000)
  mouse(.leftMouseDown, p, f); mouse(.leftMouseUp, p, f)
  if a[1] == "dclick" { mouse(.leftMouseDown, p, f, clicks: 2); mouse(.leftMouseUp, p, f, clicks: 2) }
case "drag":
  checkFront()
  let p = global(a[3], a[4]), q = global(a[5], a[6]), f = flags(a.count > 7 ? a[7] : nil)
  mouse(.mouseMoved, p); usleep(100_000)
  mouse(.leftMouseDown, p, f)
  for i in 1...30 {
    let t = CGFloat(i) / 30
    mouse(.leftMouseDragged, CGPoint(x: p.x + (q.x - p.x) * t, y: p.y + (q.y - p.y) * t), f)
  }
  usleep(150_000)
  mouse(.leftMouseUp, q, f)
case "scroll":
  checkFront()
  let p = global(a[3], a[4])
  mouse(.mouseMoved, p)
  let e = CGEvent(scrollWheelEvent2Source: nil, units: .pixel, wheelCount: 1, wheel1: Int32(a[5])!, wheel2: 0, wheel3: 0)!
  e.location = p
  e.post(tap: .cghidEventTap)
default:
  fail("unknown command \(a[1])")
}
