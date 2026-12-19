import Foundation

/// What a model is, as the plugin runs it: its output type, its labels and its input size.
/// `ModelDescription.java` reads the same fields on Android; both run `test-vectors/models.json`.
public struct ModelDescription: Equatable {
    /// The output types the plugin decodes.
    public static let decoded = [YoloxLayout.type]

    public let outputType: String
    public let labels: [String]
    public let inputWidth: Int
    public let inputHeight: Int

    public init(outputType: String, labels: [String], inputWidth: Int, inputHeight: Int) {
        self.outputType = outputType
        self.labels = labels
        self.inputWidth = inputWidth
        self.inputHeight = inputHeight
    }

    /// Some fields or none, as the metadata or the option gives them.
    public struct Fields: Equatable {
        var outputType: String?
        var labels: [String]?
        var width: Int?
        var height: Int?

        public init() {}
    }

    /// The option's fields. A field of the wrong type is refused as `invalid-options`, since the app wrote it.
    public static func given(_ value: Any?) throws -> Fields {
        var fields = Fields()
        guard let value = value, !(value is NSNull) else { return fields }
        guard let json = value as? [String: Any] else { throw Refusal.invalid("description is not an object") }
        if let type = present(json, "outputType") {
            guard let text = type as? String, !text.isEmpty else { throw Refusal.invalid("description.outputType is not a string") }
            fields.outputType = text
        }
        if let labels = present(json, "labels") {
            guard let read = Self.labels(labels) else {
                throw Refusal.invalid("description.labels is not a list of strings with at least one")
            }
            fields.labels = read
        }
        if let size = present(json, "inputSize") {
            guard let read = Self.size(size) else {
                throw Refusal.invalid("description.inputSize is not a width and a height in whole pixels above 0")
            }
            fields.width = read.width
            fields.height = read.height
        }
        return fields
    }

    /// The metadata entry's fields. A field of the wrong type, or text that is not JSON, reads as missing.
    public static func metadata(_ text: String?) -> Fields {
        var fields = Fields()
        guard let data = text?.data(using: .utf8),
              let json = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else { return fields }
        if let type = present(json, "outputType") as? String, !type.isEmpty { fields.outputType = type }
        fields.labels = present(json, "labels").flatMap(labels)
        if let size = present(json, "inputSize").flatMap(size) {
            fields.width = size.width
            fields.height = size.height
        }
        return fields
    }

    /// The description to run the model by: the metadata's fields with the option's in their
    /// place. Refused when a field is missing from both, or the plugin does not decode the type.
    public static func resolve(metadata: Fields, given: Fields) throws -> ModelDescription {
        let type = given.outputType ?? metadata.outputType
        let labels = given.labels ?? metadata.labels
        let width = given.width ?? metadata.width
        let height = given.height ?? metadata.height
        var missing: [String] = []
        if type == nil { missing.append("outputType") }
        if labels == nil { missing.append("labels") }
        if width == nil || height == nil { missing.append("inputSize") }
        guard let type = type, let labels = labels, let width = width, let height = height else {
            throw Refusal(code: "missing-description",
                          message: "The model's metadata does not give \(missing.joined(separator: ", ")): pass them in description")
        }
        guard decoded.contains(type) else {
            throw Refusal(code: "unsupported-output-type",
                          message: "The plugin decodes the output type \(decoded.joined(separator: ", ")), not \(type)")
        }
        return ModelDescription(outputType: type, labels: labels, inputWidth: width, inputHeight: height)
    }

    /// The API's `LoadedDescription`.
    public var json: [String: Any] {
        ["outputType": outputType, "labels": labels, "inputSize": ["width": inputWidth, "height": inputHeight]]
    }

    private static func present(_ from: [String: Any], _ key: String) -> Any? {
        guard let value = from[key], !(value is NSNull) else { return nil }
        return value
    }

    /// A list of strings with at least one, or nil.
    private static func labels(_ value: Any) -> [String]? {
        guard let list = value as? [Any], !list.isEmpty else { return nil }
        var labels: [String] = []
        for item in list {
            guard let label = item as? String else { return nil }
            labels.append(label)
        }
        return labels
    }

    /// A width and a height in whole pixels above 0, or nil.
    private static func size(_ value: Any) -> (width: Int, height: Int)? {
        guard let json = value as? [String: Any], let width = whole(json["width"]), let height = whole(json["height"]) else { return nil }
        return (width, height)
    }

    private static func whole(_ value: Any?) -> Int? {
        // A JSON boolean bridges to NSNumber too.
        guard let number = value as? NSNumber, CFGetTypeID(number) != CFBooleanGetTypeID() else { return nil }
        let double = number.doubleValue
        guard double >= 1, double <= Double(1 << 16), double == double.rounded() else { return nil }
        return Int(double)
    }
}

/// A `loadModel()` call's options, checked before any file is opened. `LoadRequest.java` makes
/// the same checks on Android.
public struct LoadRequest {
    /// The model's location: a file on the device, or a path inside the app's bundle.
    public enum Location: Equatable {
        case file(String)
        case bundle(String)
    }

    public let location: Location
    public let given: ModelDescription.Fields

    public init(_ options: [String: Any]) throws {
        guard let path = options["path"] as? String, !path.isEmpty else { throw Refusal.invalid("path is required") }
        given = try ModelDescription.given(options["description"])
        if let scheme = path.range(of: "://"), scheme.lowerBound > path.startIndex {
            guard path[..<scheme.lowerBound].lowercased() == "file" else {
                throw Refusal(code: "network-url", message: "path is a URL, not a file on the device")
            }
            guard let url = URL(string: path), url.isFileURL, !url.path.isEmpty else {
                throw Refusal.invalid("path is not a file URL")
            }
            location = .file(url.path)
        } else if path.hasPrefix("/") {
            location = .file(path)
        } else {
            location = .bundle(path)
        }
    }
}
