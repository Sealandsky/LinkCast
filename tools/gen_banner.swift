import AppKit

// LinkCast 品牌横幅生成源（macOS / Swift + AppKit）。
// 改设计请改本文件，然后运行 tools/gen_banner.sh 同步产出两份 PNG。
// NSImage 在 Retina 屏按 2x 渲染：声明 640x360，实际输出 1280x720。

let W: CGFloat = 640, H: CGFloat = 360
let img = NSImage(size: NSSize(width: W, height: H))
img.lockFocus()
guard let ctx = NSGraphicsContext.current?.cgContext else { fatalError() }

func rgb(_ r: CGFloat, _ g: CGFloat, _ b: CGFloat, _ a: CGFloat = 1) -> NSColor {
    NSColor(calibratedRed: r/255, green: g/255, blue: b/255, alpha: a)
}
let blue  = rgb(30, 111, 255)
let white = rgb(245, 249, 255)
let sub   = rgb(140, 165, 200)

func roundRect(_ x: CGFloat, _ y: CGFloat, _ w: CGFloat, _ h: CGFloat, _ r: CGFloat) -> NSBezierPath {
    NSBezierPath(roundedRect: NSRect(x: x, y: y, width: w, height: h), xRadius: r, yRadius: r)
}

// 背景渐变 + 居中光晕
let grad = NSGradient(starting: rgb(10, 18, 30), ending: rgb(16, 36, 62))!
grad.draw(in: NSRect(x: 0, y: 0, width: W, height: H), angle: 20)
for (r, a) in [(250 as CGFloat, 0.05 as CGFloat), (180, 0.05), (120, 0.06)] {
    ctx.setFillColor(rgb(40, 110, 230, a).cgColor)
    ctx.fillEllipse(in: CGRect(x: 320-r, y: 180-r, width: r*2, height: r*2))
}

// ---- 电视屏幕（内容组合左半部分，整体居中）----
let screen = roundRect(85, 139, 170, 105, 12)
rgb(14, 32, 56).setFill(); screen.fill()
ctx.saveGState()
screen.addClip()
let inner = NSGradient(starting: rgb(22, 62, 130), ending: rgb(11, 28, 56))!
inner.draw(in: NSRect(x: 85, y: 139, width: 170, height: 105), angle: 45)
ctx.restoreGState()
blue.setStroke(); screen.lineWidth = 5; screen.stroke()

// 投屏波纹放在屏幕内部中央
let cx: CGFloat = 170, cy: CGFloat = 163
for (i, alpha) in [0.55, 0.8, 1.0].enumerated() {
    let r: CGFloat = 16 + CGFloat(i) * 13
    let p = NSBezierPath()
    p.appendArc(withCenter: NSPoint(x: cx, y: cy), radius: r,
                startAngle: 26, endAngle: 154, clockwise: false)
    rgb(198, 224, 255, alpha).setStroke()
    p.lineWidth = 5; p.lineCapStyle = .round; p.stroke()
}
white.setFill()
NSBezierPath(ovalIn: NSRect(x: cx-6, y: cy-6, width: 12, height: 12)).fill()

// 底座
blue.setFill()
roundRect(155, 124, 30, 12, 3).fill()
roundRect(140, 117, 60, 6, 3).fill()

// ---- 文字（组合右半部分）----
let titleFont = NSFont(name: "Helvetica Neue Bold", size: 50) ?? NSFont.boldSystemFont(ofSize: 50)
("LinkCast" as NSString).draw(in: NSRect(x: 305, y: 179, width: 300, height: 72),
    withAttributes: [.font: titleFont, .foregroundColor: white])
blue.setFill(); roundRect(307, 170, 48, 5, 2.5).fill()
let subFont = NSFont(name: "Helvetica Neue Medium", size: 16) ?? NSFont.systemFont(ofSize: 16)
("SCREEN MIRRORING" as NSString).draw(in: NSRect(x: 307, y: 139, width: 300, height: 26),
    withAttributes: [.font: subFont, .foregroundColor: sub, .kern: 2.4])

img.unlockFocus()
let rep = NSBitmapImageRep(data: img.tiffRepresentation!)!
let png = rep.representation(using: .png, properties: [:])!
try! png.write(to: URL(fileURLWithPath: "/tmp/linkcast_banner_raw.png"))
print("raw written")
