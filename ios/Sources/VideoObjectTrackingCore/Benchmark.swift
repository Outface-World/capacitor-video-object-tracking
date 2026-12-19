import Foundation

/// A loaded model that runs one input to one output: `CoreMLRunner` on a device, fakes in the tests.
public protocol ModelRunner: AnyObject {
    var inputs: [Tensor] { get }
    var outputs: [Tensor] { get }
    /// Run the model once on the first input's floats, filling the first output's.
    func run(_ input: [Float], _ output: inout [Float]) throws
}

/// Times a model alone: warm-up runs first, untimed, then timed runs on the same generated input,
/// and the median of the timed. `Benchmark.java` on Android.
public struct Benchmark: Equatable {
    public static let warmUpRuns = 3
    public static let runs = 10

    public let medianMs: Double
    public let runs: Int
    public let warmUpRuns: Int

    /// Input values spread over the 0–255 the plugin feeds a model, the same on every call.
    static func generate(_ input: inout [Float]) {
        for i in input.indices { input[i] = Float((UInt64(i) &* 2_654_435_761) >> 24 & 0xff) }
    }

    static func median(_ values: [UInt64]) -> Double {
        let sorted = values.sorted()
        let n = sorted.count
        return n % 2 == 1 ? Double(sorted[n / 2]) : (Double(sorted[n / 2 - 1]) + Double(sorted[n / 2])) / 2
    }

    /// `clock`: nanoseconds.
    static func run(_ runner: ModelRunner, input: inout [Float], output: inout [Float], warmUpRuns: Int = warmUpRuns,
                    runs: Int = runs, clock: () -> UInt64 = { DispatchTime.now().uptimeNanoseconds }) throws -> Benchmark {
        generate(&input)
        for _ in 0..<warmUpRuns { try runner.run(input, &output) }
        var times: [UInt64] = []
        for _ in 0..<runs {
            let began = clock()
            try runner.run(input, &output)
            times.append(clock() - began)
        }
        return Benchmark(medianMs: median(times) / 1e6, runs: runs, warmUpRuns: warmUpRuns)
    }
}
