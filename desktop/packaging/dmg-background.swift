// dmgbuild combines these two resolutions into one Finder background.
import AppKit

let size = NSSize(width: 560, height: 300)
let output = URL(fileURLWithPath: CommandLine.arguments[1], isDirectory: true)
for scale in [1, 2] {
    let image = NSBitmapImageRep(bitmapDataPlanes: nil,
        pixelsWide: Int(size.width) * scale, pixelsHigh: Int(size.height) * scale,
        bitsPerSample: 8, samplesPerPixel: 4, hasAlpha: true, isPlanar: false,
        colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0)!
    image.size = size
    NSGraphicsContext.saveGraphicsState()
    NSGraphicsContext.current = NSGraphicsContext(bitmapImageRep: image)

    // Finder draws dark icon labels over custom backgrounds, even in dark mode.
    NSGradient(starting: NSColor(srgbRed: 0.978, green: 0.991, blue: 1, alpha: 1),
               ending: NSColor(srgbRed: 0.864, green: 0.965, blue: 0.948, alpha: 1))!
        .draw(in: NSRect(origin: .zero, size: size), angle: 270)
    let instruction = NSAttributedString(string: "Drag Kleer to Applications", attributes: [
        .font: NSFont.systemFont(ofSize: 23, weight: .semibold),
        .foregroundColor: NSColor(srgbRed: 0.063, green: 0.087, blue: 0.118, alpha: 1)
    ])
    instruction.draw(at: NSPoint(x: (size.width - instruction.size().width) / 2, y: size.height - 67))

    let y = size.height - 154  // Match the icon centers in dmg.py. AppKit measures from the bottom.
    let arrow = NSBezierPath()
    arrow.move(to: NSPoint(x: 232, y: y))
    arrow.line(to: NSPoint(x: 328, y: y))
    arrow.move(to: NSPoint(x: 309, y: y + 19))
    arrow.line(to: NSPoint(x: 328, y: y))
    arrow.line(to: NSPoint(x: 309, y: y - 19))
    arrow.lineWidth = 6
    arrow.lineCapStyle = .round
    arrow.lineJoinStyle = .round
    NSColor(srgbRed: 0.052, green: 0.562, blue: 0.43, alpha: 1).setStroke()
    arrow.stroke()
    NSGraphicsContext.restoreGraphicsState()

    let filename = scale == 1 ? "install.png" : "install@2x.png"
    try image.representation(using: .png, properties: [:])!.write(to: output.appendingPathComponent(filename))
}
