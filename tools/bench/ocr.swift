// Reads the text on a phone screenshot with Apple's Vision (on this Mac, nothing sent anywhere).
//   ocr <width> <height> <raw RGBA file>   → one line per text: x y w h<TAB>text  (pixels, origin top left)
// The bench's independent eye: what the cover really shows (name, app, buttons, a banner over the card), not what
// the app says it showed.
import Foundation
import Vision
import CoreGraphics

let a = CommandLine.arguments
guard a.count == 4, let w = Int(a[1]), let h = Int(a[2]), let data = FileManager.default.contents(atPath: a[3]),
      data.count >= w * h * 4 else {
    FileHandle.standardError.write("usage: ocr <width> <height> <raw rgba file>\n".data(using: .utf8)!); exit(2)
}
let provider = CGDataProvider(data: data.prefix(w * h * 4) as CFData)!
let image = CGImage(width: w, height: h, bitsPerComponent: 8, bitsPerPixel: 32, bytesPerRow: w * 4,
                    space: CGColorSpaceCreateDeviceRGB(),
                    bitmapInfo: CGBitmapInfo(rawValue: CGImageAlphaInfo.premultipliedLast.rawValue),
                    provider: provider, decode: nil, shouldInterpolate: false, intent: .defaultIntent)!
let req = VNRecognizeTextRequest()
req.recognitionLevel = .accurate
req.usesLanguageCorrection = false
req.recognitionLanguages = ["cs-CZ", "en-US", "ru-RU"]
try VNImageRequestHandler(cgImage: image, options: [:]).perform([req])
for o in req.results ?? [] {
    guard let t = o.topCandidates(1).first else { continue }
    let b = o.boundingBox   // normalised, origin bottom left
    let x = Int(b.minX * Double(w)), y = Int((1 - b.maxY) * Double(h))
    print("\(x) \(y) \(Int(b.width * Double(w))) \(Int(b.height * Double(h)))\t\(t.string)")
}
